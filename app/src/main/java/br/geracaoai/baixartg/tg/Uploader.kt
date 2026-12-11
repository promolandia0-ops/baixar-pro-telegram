package br.geracaoai.baixartg.tg

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.*
import org.drinkless.tdlib.TdApi
import java.io.File
import java.io.FileOutputStream

object Uploader {
    @Volatile private var saved: Long = 0
    /** Saiu da conta: esquece o chat. Sem isto, ao entrar com outra conta os envios (e o "Limpar repetidos")
     *  iam para o chat privado com a conta ANTIGA, e não para as Mensagens Salvas da conta nova. */
    fun forgetChat() { saved = 0 }
    suspend fun savedChat(): Long {
        if (saved != 0L) return saved
        val me = Td.send(TdApi.GetMe()); saved = Td.send(TdApi.CreatePrivateChat(me.id, false)).id; return saved
    }

    private class Info(val dur: Int, val w: Int, val h: Int, val thumb: File?, val tw: Int = 0, val th: Int = 0)
    private fun probe(f: File): Info {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(f.absolutePath)
            val dur = ((r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0) / 1000).toInt()
            var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
            // a miniatura mantém a proporção (ex.: 320x180): manda o tamanho real dela, não 320x320 fixo
            val bmp = try { r.getScaledFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 320) } catch (_: Throwable) { null }
            val tw = bmp?.width ?: 0; val th = bmp?.height ?: 0
            val thumb = bmp?.let { b -> try { File(f.parentFile, f.name + ".jpg").also { t -> FileOutputStream(t).use { b.compress(Bitmap.CompressFormat.JPEG, 80, it) } } } catch (_: Throwable) { null } finally { b.recycle() } }
            Info(dur, w, h, thumb, tw, th)
        } catch (_: Throwable) { Info(0, 0, 0, null) }
        finally { try { r.release() } catch (_: Throwable) {} }
    }

    /** Envia para Mensagens Salvas. Foto = foto, vídeo = vídeo. Nunca figurinha/arquivo para mídia. */
    suspend fun upload(file: File, caption: String, asVideo: Boolean = true, onProgress: (Float) -> Unit): TdApi.Message {
        if (asVideo) {
            val prepared = withContext(Dispatchers.IO) { br.geracaoai.baixartg.core.VideoSend.prepare(file) }
            val temps = if (prepared != file) listOf(prepared) else emptyList()
            try {
                return upload0(prepared, caption, Kind.VIDEO, onProgress)
            } finally {
                temps.forEach { try { if (it.exists() && it != file) it.delete() } catch (_: Exception) {} }
            }
        }
        val prepared = withContext(Dispatchers.IO) { br.geracaoai.baixartg.core.PhotoSend.prepare(file) }
        try {
            val kind = if (prepared.mode == br.geracaoai.baixartg.core.PhotoSend.Mode.ANIMATION) Kind.ANIM else Kind.PHOTO
            return upload0(prepared.file, caption, kind, onProgress, prepared.w, prepared.h)
        } finally {
            if (prepared.temp) try { prepared.file.delete() } catch (_: Exception) {}
        }
    }

    private enum class Kind { VIDEO, PHOTO, ANIM }

    private suspend fun upload0(file: File, caption: String, kind: Kind, onProgress: (Float) -> Unit, pw: Int = 0, ph: Int = 0): TdApi.Message {
        val chat = savedChat()
        if (kind == Kind.VIDEO) {
            val ext = file.extension.lowercase()
            if (ext in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")) {
                throw IllegalStateException("O arquivo não é um vídeo (veio uma imagem (capa)).")
            }
        }
        val info = if (kind == Kind.VIDEO) withContext(Dispatchers.IO) { probe(file) } else Info(0, 0, 0, null)
        val cap = TdApi.FormattedText(if (br.geracaoai.baixartg.Prefs.sendCaption) caption.take(1000) else "", emptyArray())
        val thumb = info.thumb?.let { t -> TdApi.InputThumbnail().apply { thumbnail = TdApi.InputFileLocal(t.absolutePath); width = info.tw.takeIf { it > 0 } ?: 320; height = info.th.takeIf { it > 0 } ?: 320 } }
        val content: TdApi.InputMessageContent = when (kind) {
            Kind.VIDEO -> TdApi.InputMessageVideo().apply {
                video = TdApi.InputVideo().apply {
                    video = TdApi.InputFileLocal(file.absolutePath)
                    thumbnail = thumb
                    duration = info.dur
                    width = info.w
                    height = info.h
                    supportsStreaming = true
                }
                this.caption = cap
            }
            Kind.ANIM -> TdApi.InputMessageAnimation().apply {
                animation = TdApi.InputAnimation().apply {
                    animation = TdApi.InputFileLocal(file.absolutePath)
                    width = pw; height = ph
                }
                this.caption = cap
            }
            Kind.PHOTO -> {
                val (w, h) = if (pw > 0 && ph > 0) pw to ph else photoSize(file)
                TdApi.InputMessagePhoto().apply {
                    photo = TdApi.InputPhoto().apply {
                        photo = TdApi.InputFileLocal(file.absolutePath)
                        width = w; height = h
                    }
                    this.caption = cap
                }
            }
        }
        try {
            val tmp = Td.send(TdApi.SendMessage().apply { chatId = chat; inputMessageContent = content; options = TdApi.MessageSendOptions().apply { disableNotification = true } })
            val fileId = fileOf(tmp)?.id ?: -1
            val job = CoroutineScope(Dispatchers.Default).launch {
                Td.fileUpdates.collect { f -> if (f.id == fileId && f.expectedSize > 0) onProgress(f.remote.uploadedSize.toFloat() / f.expectedSize) }
            }
            val res = try { Td.awaitSend(tmp.id) } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    try { Td.send(TdApi.DeleteMessages(chat, longArrayOf(tmp.id), true)) } catch (_: Exception) {}
                    if (fileId > 0) try { Td.send(TdApi.CancelPreliminaryUploadFile(fileId)) } catch (_: Exception) {}
                }
                throw e
            } finally { job.cancel() }
            val msg = res.message ?: throw TdException(res.error?.code ?: 0, res.error?.message ?: "Falha no envio")
            if (msg.sendingState != null || msg.chatId != chat) throw TdException(0, "Telegram não confirmou o envio")
            return msg
        } finally { info.thumb?.delete() }
    }

    private fun fileOf(m: TdApi.Message): TdApi.File? = when (val c = m.content) {
        is TdApi.MessageVideo -> c.video.video
        is TdApi.MessagePhoto -> c.photo.sizes.maxByOrNull { it.photo.expectedSize }?.photo
        is TdApi.MessageAnimation -> c.animation.animation
        is TdApi.MessageDocument -> c.document.document
        else -> null
    }

    private fun photoSize(f: File): Pair<Int, Int> = try {
        val opt = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, opt)
        (opt.outWidth.coerceAtLeast(0)) to (opt.outHeight.coerceAtLeast(0))
    } catch (_: Throwable) { 0 to 0 }
}
