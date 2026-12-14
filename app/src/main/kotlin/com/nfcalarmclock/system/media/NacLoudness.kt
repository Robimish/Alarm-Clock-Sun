package com.nfcalarmclock.system.media

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import com.nfcalarmclock.log.NacLog
import com.nfcalarmclock.system.getDeviceProtectedStorageContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10

/**
 * Measures how loud a sound is, so that every sound can be played at about the same
 * level (2.16).
 *
 * Some sounds are mastered very loud and others very quiet: at the same volume
 * setting, one is barely heard and the next one is a blast. Each sound is measured
 * once, the first time it is played (a preview in the sound picker counts), and the
 * correction is kept, keyed by its uri.
 *
 * The measure is a gated mean power: the sound is cut into blocks of 400 ms, blocks
 * of near silence are left out, and the power of the rest is averaged. It is the idea
 * of LUFS, without the frequency weighting, which is plenty to tell a loud sound
 * from a quiet one.
 */
object NacLoudness
{

	/**
	 * Level every sound is brought to. [Units: dBFS, mean power]
	 *
	 * Loud pop music sits around -10, a quiet ringtone around -25 or below.
	 */
	private const val TARGET_DB = -16.0

	/**
	 * Most a quiet sound is raised. [Units: dB]
	 */
	const val MAX_BOOST_DB = 12.0

	/**
	 * Most a loud sound is lowered. [Units: dB]
	 */
	private const val MAX_CUT_DB = -18.0

	/**
	 * Blocks below this level count as silence and are left out. [Units: dBFS]
	 */
	private const val SILENCE_DB = -60.0

	/**
	 * Length of a block. [Units: sec]
	 */
	private const val BLOCK_SECONDS = 0.4

	/**
	 * Only the start of a long sound is measured. [Units: microseconds]
	 */
	private const val MAX_ANALYSIS_US = 180_000_000L

	/**
	 * A measure that takes longer than this is given up. [Units: ms]
	 */
	private const val MAX_ANALYSIS_MILLIS = 20_000L

	/**
	 * Name of the file where the corrections are kept.
	 */
	private const val PREFS_NAME = "nac_loudness"

	/**
	 * Prefix of the keys. Changes if the way of measuring ever changes, so that old
	 * corrections are measured again.
	 */
	private const val KEY_PREFIX = "v1:"

	/**
	 * Where the corrections are kept. In device protected storage, so that they can be
	 * read by an alarm that goes off before the phone is first unlocked.
	 */
	private fun prefs(context: Context) =
		getDeviceProtectedStorageContext(context, appContext = true)
			.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

	/**
	 * Correction already measured for this sound, or null if it never was.
	 * [Units: dB]
	 */
	fun getCachedGainDb(context: Context, uri: Uri): Double?
	{
		val key = KEY_PREFIX + uri.toString()
		val prefs = prefs(context)

		return if (prefs.contains(key)) prefs.getFloat(key, 0f).toDouble() else null
	}

	/**
	 * Measure the sound and keep its correction. Slow: never on the main thread.
	 *
	 * @param shouldContinue Asked now and then. False stops the measure.
	 *
	 * @return The correction in dB, or null if the sound could not be measured.
	 */
	fun measureAndStoreGainDb(
		context: Context,
		uri: Uri,
		shouldContinue: () -> Boolean = { true }
	): Double?
	{
		val levelDb = measureLevelDb(context, uri, shouldContinue) ?: return null
		val gainDb = (TARGET_DB - levelDb).coerceIn(MAX_CUT_DB, MAX_BOOST_DB)

		NacLog.i("Loudness of $uri: level=${"%.1f".format(levelDb)} dBFS, correction=${"%.1f".format(gainDb)} dB")

		prefs(context).edit()
			.putFloat(KEY_PREFIX + uri.toString(), gainDb.toFloat())
			.apply()

		return gainDb
	}

	/**
	 * Gated mean power of the sound. [Units: dBFS]
	 */
	private fun measureLevelDb(
		context: Context,
		uri: Uri,
		shouldContinue: () -> Boolean
	): Double?
	{
		val extractor = MediaExtractor()
		var codec: MediaCodec? = null
		val startMillis = SystemClock.elapsedRealtime()

		try
		{
			extractor.setDataSource(context, uri, null)

			// First audio track
			val track = (0 until extractor.trackCount).firstOrNull {
				extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)
					?.startsWith("audio/") == true
			} ?: return null

			extractor.selectTrack(track)

			val format = extractor.getTrackFormat(track)
			val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
			val meter = Meter(
				sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
				channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))

			codec = MediaCodec.createDecoderByType(mime)
			codec.configure(format, null, null, 0)
			codec.start()

			val info = MediaCodec.BufferInfo()
			var isInputDone = false
			var isOutputDone = false

			while (!isOutputDone)
			{
				// Taking too long, or no longer wanted
				if (!shouldContinue()
					|| (SystemClock.elapsedRealtime() - startMillis > MAX_ANALYSIS_MILLIS))
				{
					NacLog.w("Loudness of $uri: measure given up")
					return null
				}

				// Feed the decoder
				if (!isInputDone)
				{
					val inIndex = codec.dequeueInputBuffer(10_000L)

					if (inIndex >= 0)
					{
						val inBuffer = codec.getInputBuffer(inIndex)!!
						val size = extractor.readSampleData(inBuffer, 0)

						if ((size < 0) || (extractor.sampleTime > MAX_ANALYSIS_US))
						{
							codec.queueInputBuffer(inIndex, 0, 0, 0L,
								MediaCodec.BUFFER_FLAG_END_OF_STREAM)
							isInputDone = true
						}
						else
						{
							codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
							extractor.advance()
						}
					}
				}

				// Read what it decoded
				val outIndex = codec.dequeueOutputBuffer(info, 10_000L)

				if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED)
				{
					val outFormat = codec.outputFormat

					meter.setFormat(
						sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE),
						channels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
						encoding = if (outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING))
						{
							outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
						}
						else
						{
							AudioFormat.ENCODING_PCM_16BIT
						})
				}
				else if (outIndex >= 0)
				{
					val outBuffer = codec.getOutputBuffer(outIndex)

					if ((outBuffer != null) && (info.size > 0))
					{
						outBuffer.position(info.offset)
						outBuffer.limit(info.offset + info.size)
						meter.add(outBuffer)
					}

					codec.releaseOutputBuffer(outIndex, false)

					if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0)
					{
						isOutputDone = true
					}
				}
			}

			return meter.levelDb()
		}
		catch (e: Exception)
		{
			NacLog.e("Loudness of $uri: unable to measure", throwable = e)
			return null
		}
		finally
		{
			try { codec?.stop() } catch (_: Exception) {}
			try { codec?.release() } catch (_: Exception) {}
			extractor.release()
		}
	}

	/**
	 * Adds up the power of the decoded sound, block by block.
	 */
	private class Meter(sampleRate: Int, channels: Int)
	{

		private var encoding: Int = AudioFormat.ENCODING_PCM_16BIT
		private var samplesPerBlock: Int = calcSamplesPerBlock(sampleRate, channels)

		private var blockSum = 0.0
		private var blockCount = 0

		private var gatedSum = 0.0
		private var gatedBlocks = 0

		private val silencePower = Math.pow(10.0, SILENCE_DB / 10.0)

		private fun calcSamplesPerBlock(sampleRate: Int, channels: Int): Int =
			(sampleRate * channels * BLOCK_SECONDS).toInt().coerceAtLeast(1)

		fun setFormat(sampleRate: Int, channels: Int, encoding: Int)
		{
			this.encoding = encoding
			samplesPerBlock = calcSamplesPerBlock(sampleRate, channels)
		}

		fun add(buffer: ByteBuffer)
		{
			val data = buffer.slice().order(ByteOrder.nativeOrder())

			if (encoding == AudioFormat.ENCODING_PCM_FLOAT)
			{
				val floats = data.asFloatBuffer()

				while (floats.hasRemaining())
				{
					addSample(floats.get().toDouble())
				}
			}
			else
			{
				val shorts = data.asShortBuffer()

				while (shorts.hasRemaining())
				{
					addSample(shorts.get() / 32768.0)
				}
			}
		}

		private fun addSample(sample: Double)
		{
			blockSum += sample * sample
			blockCount++

			if (blockCount >= samplesPerBlock)
			{
				closeBlock()
			}
		}

		private fun closeBlock()
		{
			if (blockCount == 0)
			{
				return
			}

			val power = blockSum / blockCount

			if (power > silencePower)
			{
				gatedSum += power
				gatedBlocks++
			}

			blockSum = 0.0
			blockCount = 0
		}

		/**
		 * The level, or null if the whole sound was silence.
		 */
		fun levelDb(): Double?
		{
			// A last block of at least half the usual length counts too
			if (blockCount >= samplesPerBlock / 2)
			{
				closeBlock()
			}

			return if (gatedBlocks == 0) null else 10.0 * log10(gatedSum / gatedBlocks)
		}

	}

}
