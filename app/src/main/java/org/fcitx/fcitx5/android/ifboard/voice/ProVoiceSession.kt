// SPDX-License-Identifier: LGPL-2.1-or-later
package org.fcitx.fcitx5.android.ifboard.voice

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import org.fcitx.fcitx5.android.common.ipc.IVoiceInputCallback
import org.fcitx.fcitx5.android.common.ipc.IVoiceInputProvider
import org.fcitx.fcitx5.android.input.voice.VoiceRoute

/** One user-initiated utterance. Ifboard owns the microphone; Pro only receives PCM. */
internal class ProVoiceSession(
    private val context: Context,
    private val ready: () -> Unit,
    private val level: (Float) -> Unit,
    private val partial: (String) -> Unit,
    private val result: (String) -> Unit,
    private val failure: (String) -> Unit
) : ServiceConnection {
    private val main = Handler(Looper.getMainLooper())
    private var bound = false
    private var provider: IVoiceInputProvider? = null
    @Volatile private var closed = false
    @Volatile private var finishing = false
    private var recording = false
    private var ownsSession = false
    private val timeout = Runnable { fail("ASR Pro 连接超时，请重试") }

    private fun post(action: () -> Unit) {
        main.post { if (!closed) action() }
    }

    fun start() {
        val target = ComponentName(VoiceRoute.PRO_PACKAGE, VoiceRoute.PRO_SERVICE)
        val intent = Intent().setComponent(target)
        bound = runCatching { context.bindService(intent, this, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
        if (!bound) fail("无法连接 ASR Pro，请检查版本或关闭内嵌模式")
        else main.postDelayed(timeout, 5000L)
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (closed || provider != null) return
        val remote = IVoiceInputProvider.Stub.asInterface(binder)
        provider = remote
        // The provider atomically checks its enable switch and busy state at start.
        try { remote.startSession(callback) }
        catch (_: Exception) { fail("ASR Pro 无法开始识别") }
    }

    override fun onServiceDisconnected(name: ComponentName) = fail("ASR Pro 已断开")
    override fun onNullBinding(name: ComponentName) = fail("ASR Pro 接口不可用")
    override fun onBindingDied(name: ComponentName) = fail("ASR Pro 连接已失效")

    private val callback = object : IVoiceInputCallback.Stub() {
        override fun onReady() = post {
            if (ownsSession) return@post
            ownsSession = true
            main.removeCallbacks(timeout)
            val remote = provider ?: return@post
            if (finishing) return@post fail("按住时间过短，请等提示后说话")
            recording = true
            Thread({ stream(remote) }, "Ifboard-Pro-PCM").start()
        }

        override fun onVolumeLevel(rms: Int) = post { level(rms.coerceIn(0, 32767) / 3276.7f) }
        override fun onPartialResult(text: String?) = post { if (!text.isNullOrBlank()) partial(text) }
        override fun onSegmentFinal(text: String?) = post {
            if (text.isNullOrBlank()) return@post fail("ASR Pro 没有识别到文字")
            close(cancel = false)
            result(text)
        }
        override fun onSessionEnded() = post {
            ownsSession = false
            fail("ASR Pro 没有返回文字，请检查所选模型")
        }
        override fun onError(code: Int, message: String?) = post {
            ownsSession = false
            fail(when (code) {
                403 -> "请在 ASR Pro 输入设置中允许外部输入法联动（AIDL）"
                409 -> "ASR Pro 正忙，请稍后重试"
                else -> "ASR Pro 识别失败（$code），请检查模型和网络"
            })
        }
    }

    // VoiceBar checks RECORD_AUDIO before binding. No files or audio logs.
    @SuppressLint("MissingPermission")
    private fun stream(remote: IVoiceInputProvider) {
        val rate = 16000
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val pcm = ByteArray(1280) // 40 ms
        var sent = 0L
        try {
            if (closed || finishing) return post { fail("按住时间过短，请重试") }
            val min = AudioRecord.getMinBufferSize(rate, channel, encoding)
            val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, channel,
                encoding, maxOf(min, 6400))
            try {
                if (closed || finishing) return post { fail("按住时间过短，请重试") }
                mic.startRecording()
                check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                post { if (!finishing) ready() }
                while (!closed && !finishing) {
                    val n = mic.read(pcm, 0, pcm.size)
                    if (closed) return
                    check(n > 0)
                    remote.feedAudio(if (n == pcm.size) pcm else pcm.copyOf(n), 0, n, sent / 32)
                    sent += n
                }
            } finally {
                runCatching { mic.stop() }
                mic.release()
            }
            if (!closed && sent > 0) remote.endStream()
            else post { fail("没有收到声音，请重新按住说话") }
        } catch (_: Exception) {
            post { fail("录音或传输失败，请检查麦克风占用和权限") }
        } finally { pcm.fill(0) }
    }

    fun finish() {
        finishing = true
        if (!recording) fail("请等 ASR Pro 就绪后再松手")
    }

    private fun fail(message: String) {
        if (closed) return
        close()
        failure(message)
    }

    fun close(cancel: Boolean = true) {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        if (cancel && ownsSession) runCatching { provider?.cancelSession() }
        if (bound) runCatching { context.unbindService(this) }
        bound = false
        provider = null
    }
}
