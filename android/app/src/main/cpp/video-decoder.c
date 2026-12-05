// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

#include "video-decoder.h"

#include <jni.h>

#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <android/native_window_jni.h>

#include <string.h>
#include <stdlib.h>
#include <sys/system_properties.h>

#define INPUT_BUFFER_TIMEOUT_MS 10

// Low-latency decoder configuration.
//
// Tiers are tried from most aggressive to plain, so a decoder that rejects a
// key still starts:
//   FULL     standard low-latency keys + Qualcomm vendor keys (Quest 3 = XR2 Gen 2)
//   STANDARD only the standard Android low-latency keys (API 30+)
//   BASIC    no latency keys at all (the original configuration)
//
// For A/B testing on a headset, the starting tier can be forced with
//   adb shell setprop debug.horizonstream.lowlatency 0   (BASIC)
//   adb shell setprop debug.horizonstream.lowlatency 1   (STANDARD)
//   adb shell setprop debug.horizonstream.lowlatency 2   (FULL, default)
// and reset with an empty value. It is read each time the decoder starts.
typedef enum
{
	LOW_LATENCY_TIER_BASIC = 0,
	LOW_LATENCY_TIER_STANDARD = 1,
	LOW_LATENCY_TIER_FULL = 2
} LowLatencyTier;

#define LOW_LATENCY_PROP "debug.horizonstream.lowlatency"

static const char *low_latency_tier_name(LowLatencyTier tier)
{
	switch(tier)
	{
		case LOW_LATENCY_TIER_FULL: return "full (standard + vendor)";
		case LOW_LATENCY_TIER_STANDARD: return "standard";
		default: return "basic (no low-latency keys)";
	}
}

static LowLatencyTier low_latency_start_tier(void)
{
	char value[PROP_VALUE_MAX] = { 0 };
	if(__system_property_get(LOW_LATENCY_PROP, value) > 0)
	{
		int v = atoi(value);
		if(v <= 0)
			return LOW_LATENCY_TIER_BASIC;
		if(v == 1)
			return LOW_LATENCY_TIER_STANDARD;
	}
	return LOW_LATENCY_TIER_FULL;
}

static bool codec_name_is_qualcomm(const char *name)
{
	if(!name)
		return false;
	// Codec2: c2.qti.*  OMX: OMX.qcom.*
	return strstr(name, ".qti.") != NULL || strstr(name, ".qcom.") != NULL;
}

static void apply_low_latency_keys(AMediaFormat *format, LowLatencyTier tier, bool qualcomm)
{
	if(tier >= LOW_LATENCY_TIER_STANDARD)
	{
		// KEY_LOW_LATENCY (API 30): decoder outputs each frame as soon as it is
		// decoded instead of holding a few frames back.
		AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_LOW_LATENCY, 1);
		// KEY_PRIORITY 0 = realtime.
		AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_PRIORITY, 0);
	}

	if(tier >= LOW_LATENCY_TIER_FULL && qualcomm)
	{
		// Qualcomm extensions, honoured by the XR2 decoders. Remote Play
		// streams have no B-frames, so decode order == display order and the
		// decoder can skip its reorder delay.
		AMediaFormat_setInt32(format, "vendor.qti-ext-dec-low-latency.enable", 1);
		AMediaFormat_setInt32(format, "vendor.qti-ext-dec-picture-order.enable", 1);
		// Run the decoder clocks as fast as possible instead of pacing to the
		// frame rate. Only set on Qualcomm: other vendors reject it.
		AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_OPERATING_RATE, 32767);
	}
}

static void *android_chiaki_video_decoder_output_thread_func(void *user);

ChiakiErrorCode android_chiaki_video_decoder_init(AndroidChiakiVideoDecoder *decoder, ChiakiLog *log, int32_t target_width, int32_t target_height, ChiakiCodec codec)
{
	decoder->log = log;
	decoder->codec = NULL;
	decoder->timestamp_cur = 0;
	decoder->target_width = target_width;
	decoder->target_height = target_height;
	decoder->target_codec = codec;
	decoder->shutdown_output = false;
	decoder->rendered_first_output = false;
	return chiaki_mutex_init(&decoder->codec_mutex, false);
}

static void kill_decoder(AndroidChiakiVideoDecoder *decoder)
{
	chiaki_mutex_lock(&decoder->codec_mutex);
	decoder->shutdown_output = true;
	ssize_t codec_buf_index = AMediaCodec_dequeueInputBuffer(decoder->codec, 1000);
	if(codec_buf_index >= 0)
	{
		CHIAKI_LOGI(decoder->log, "Video Decoder sending EOS buffer");
		AMediaCodec_queueInputBuffer(decoder->codec, (size_t)codec_buf_index, 0, 0, decoder->timestamp_cur++, AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
		AMediaCodec_stop(decoder->codec);
		chiaki_mutex_unlock(&decoder->codec_mutex);
		chiaki_thread_join(&decoder->output_thread, NULL);
	}
	else
	{
		CHIAKI_LOGE(decoder->log, "Failed to get input buffer for shutting down Video Decoder!");
		AMediaCodec_stop(decoder->codec);
		chiaki_mutex_unlock(&decoder->codec_mutex);
	}
	AMediaCodec_delete(decoder->codec);
	decoder->codec = NULL;
	decoder->shutdown_output = false;
}

void android_chiaki_video_decoder_fini(AndroidChiakiVideoDecoder *decoder)
{
	if(decoder->codec)
		kill_decoder(decoder);
	chiaki_mutex_fini(&decoder->codec_mutex);
}

void android_chiaki_video_decoder_set_surface(AndroidChiakiVideoDecoder *decoder, JNIEnv *env, jobject surface)
{
	chiaki_mutex_lock(&decoder->codec_mutex);

	if(!surface)
	{
		if(decoder->codec)
		{
			// kill_decoder() owns codec_mutex while it stops the codec and joins
			// the output thread. Release our setter lock first to avoid recursively
			// locking the non-recursive mutex during activity/surface teardown.
			chiaki_mutex_unlock(&decoder->codec_mutex);
			kill_decoder(decoder);
			CHIAKI_LOGI(decoder->log, "Decoder shut down after surface was removed");
			return;
		}
		chiaki_mutex_unlock(&decoder->codec_mutex);
		return;
	}

	if(decoder->codec)
	{
#if __ANDROID_API__ >= 23
		CHIAKI_LOGI(decoder->log, "Video decoder already initialized, swapping surface");
		ANativeWindow *new_window = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
		AMediaCodec_setOutputSurface(decoder->codec, new_window);
		ANativeWindow_release(decoder->window);
		decoder->window = new_window;
#else
		CHIAKI_LOGE(decoder->log, "Video Decoder already initialized");
#endif
		goto beach;
	}

	decoder->window = ANativeWindow_fromSurface(env, surface);

	const char *mime = chiaki_codec_is_h265(decoder->target_codec) ? "video/hevc" : "video/avc";
	CHIAKI_LOGI(decoder->log, "Initializing decoder with mime %s", mime);

	media_status_t r = AMEDIA_ERROR_UNKNOWN;
	for(LowLatencyTier tier = low_latency_start_tier(); ; tier--)
	{
		// A codec whose configure() or start() failed is in an undefined
		// state, so every attempt gets a fresh instance.
		decoder->codec = AMediaCodec_createDecoderByType(mime);
		if(!decoder->codec)
		{
			CHIAKI_LOGE(decoder->log, "Failed to create AMediaCodec for mime type %s", mime);
			goto error_surface;
		}

		char *codec_name = NULL;
		bool qualcomm = false;
		if(AMediaCodec_getName(decoder->codec, &codec_name) == AMEDIA_OK && codec_name)
		{
			qualcomm = codec_name_is_qualcomm(codec_name);
		}
		// Without vendor keys, FULL is the same as STANDARD: skip the retry.
		if(tier == LOW_LATENCY_TIER_FULL && !qualcomm)
			tier = LOW_LATENCY_TIER_STANDARD;

		AMediaFormat *format = AMediaFormat_new();
		AMediaFormat_setString(format, AMEDIAFORMAT_KEY_MIME, mime);
		AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_WIDTH, decoder->target_width);
		AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_HEIGHT, decoder->target_height);
		apply_low_latency_keys(format, tier, qualcomm);

		r = AMediaCodec_configure(decoder->codec, format, decoder->window, NULL, 0);
		if(r == AMEDIA_OK)
		{
			r = AMediaCodec_start(decoder->codec);
			if(r != AMEDIA_OK)
				CHIAKI_LOGE(decoder->log, "AMediaCodec_start() failed with low-latency tier %s: %d",
					low_latency_tier_name(tier), (int)r);
		}
		else
		{
			CHIAKI_LOGE(decoder->log, "AMediaCodec_configure() failed with low-latency tier %s: %d",
				low_latency_tier_name(tier), (int)r);
		}
		AMediaFormat_delete(format);

		if(r == AMEDIA_OK)
		{
			CHIAKI_LOGI(decoder->log, "Video decoder %s started, low-latency tier: %s",
				codec_name ? codec_name : "(unknown)", low_latency_tier_name(tier));
			if(tier >= LOW_LATENCY_TIER_STANDARD)
			{
				// Report what the decoder actually accepted. Absent keys mean
				// it ignored them, which is harmless.
				AMediaFormat *in_format = AMediaCodec_getInputFormat(decoder->codec);
				if(in_format)
				{
					int32_t ll = -1;
					AMediaFormat_getInt32(in_format, AMEDIAFORMAT_KEY_LOW_LATENCY, &ll);
					CHIAKI_LOGI(decoder->log, "Video decoder input format: %s (low-latency=%d)",
						AMediaFormat_toString(in_format), (int)ll);
					AMediaFormat_delete(in_format);
				}
			}
			if(codec_name)
				AMediaCodec_releaseName(decoder->codec, codec_name);
			break;
		}

		if(codec_name)
			AMediaCodec_releaseName(decoder->codec, codec_name);
		AMediaCodec_delete(decoder->codec);
		decoder->codec = NULL;

		if(tier == LOW_LATENCY_TIER_BASIC)
			goto error_surface;
		CHIAKI_LOGW(decoder->log, "Retrying video decoder with fewer low-latency options");
	}

	ChiakiErrorCode err = chiaki_thread_create(&decoder->output_thread, android_chiaki_video_decoder_output_thread_func, decoder);
	if(err != CHIAKI_ERR_SUCCESS)
	{
		CHIAKI_LOGE(decoder->log, "Failed to create output thread for AMediaCodec");
		goto error_codec;
	}

	goto beach;

error_codec:
	AMediaCodec_delete(decoder->codec);
	decoder->codec = NULL;

error_surface:
	ANativeWindow_release(decoder->window);
	decoder->window = NULL;

beach:
	chiaki_mutex_unlock(&decoder->codec_mutex);
}

bool android_chiaki_video_decoder_video_sample(uint8_t *buf, size_t buf_size, int32_t frames_lost, bool frame_recovered, void *user)
{
	bool r = true;
	AndroidChiakiVideoDecoder *decoder = user;
	chiaki_mutex_lock(&decoder->codec_mutex);

	if(frames_lost > 0)
	{
		CHIAKI_LOGD(decoder->log, "Video sample reported %d lost frames", (int)frames_lost);
	}

	if(!decoder->codec)
	{
		CHIAKI_LOGE(decoder->log, "Received video data, but decoder is not initialized!");
		goto beach;
	}

	while(buf_size > 0)
	{
		ssize_t codec_buf_index = AMediaCodec_dequeueInputBuffer(decoder->codec, INPUT_BUFFER_TIMEOUT_MS * 1000);
		if(codec_buf_index < 0)
		{
			CHIAKI_LOGE(decoder->log, "Failed to get input buffer");
			r = false;
			goto beach;
		}

		size_t codec_buf_size;
		uint8_t *codec_buf = AMediaCodec_getInputBuffer(decoder->codec, (size_t)codec_buf_index, &codec_buf_size);
		size_t codec_sample_size = buf_size;
		if(codec_sample_size > codec_buf_size)
		{
			//CHIAKI_LOGD(decoder->log, "Sample is bigger than buffer, splitting");
			codec_sample_size = codec_buf_size;
		}
		memcpy(codec_buf, buf, codec_sample_size);
		media_status_t r = AMediaCodec_queueInputBuffer(decoder->codec, (size_t)codec_buf_index, 0, codec_sample_size, decoder->timestamp_cur++, 0); // timestamp just raised by 1 for maximum realtime
		if(r != AMEDIA_OK)
		{
			CHIAKI_LOGE(decoder->log, "AMediaCodec_queueInputBuffer() failed: %d", (int)r);
		}
		buf += codec_sample_size;
		buf_size -= codec_sample_size;

	}

beach:
	chiaki_mutex_unlock(&decoder->codec_mutex);
	return r;
}

static void *android_chiaki_video_decoder_output_thread_func(void *user)
{
	AndroidChiakiVideoDecoder *decoder = user;

	while(1)
	{
		AMediaCodecBufferInfo info;
		ssize_t status = AMediaCodec_dequeueOutputBuffer(decoder->codec, &info, -1);
		if(status >= 0)
		{
			// This decoder is always configured with an output Surface. Surface
			// output buffers commonly report size == 0 (the pixels live in the
			// GraphicBuffer), but they still must be released with render=true.
			// Quest otherwise decodes the stream and drops every frame before it
			// reaches the SurfaceTexture/OpenXR compositor.
			media_status_t release_status = AMediaCodec_releaseOutputBuffer(
				decoder->codec, (size_t)status, true);
			if(release_status != AMEDIA_OK)
			{
				CHIAKI_LOGE(decoder->log,
					"Failed to render decoder output buffer: %d",
					(int)release_status);
			}
			else if(!decoder->rendered_first_output)
			{
				decoder->rendered_first_output = true;
				CHIAKI_LOGI(decoder->log,
					"First decoded video buffer released to the output Surface");
			}
			if(info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM)
			{
				CHIAKI_LOGI(decoder->log, "AMediaCodec reported EOS");
				break;
			}
		}
		else
		{
			chiaki_mutex_lock(&decoder->codec_mutex);
			bool shutdown = decoder->shutdown_output;
			chiaki_mutex_unlock(&decoder->codec_mutex);
			if(shutdown)
			{
				CHIAKI_LOGI(decoder->log, "Video Decoder Output Thread detected shutdown after reported error");
				break;
			}
		}
	}

	CHIAKI_LOGI(decoder->log, "Video Decoder Output Thread exiting");

	return NULL;
}
