package br.geracaoai.baixartg.core

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import br.geracaoai.baixartg.R
import br.geracaoai.baixartg.ui.MainActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onEach

/** "Salvar grupo inteiro" em primeiro plano (tela apagada): notificação com progresso, Pausar e Parar. */
class GroupCopyService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wl: PowerManager.WakeLock? = null
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        try { startForeground(ID, notif("Salvar grupo inteiro…", 0, 0, false), type) }
        catch (e: Exception) {
            CrashLog.write("salvar grupo: startForeground recusado", e)
            try { startForeground(ID, notif("Salvar grupo inteiro…", 0, 0, false), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) } catch (_: Exception) {}
        }
        when (intent?.action) {
            PAUSE -> GroupCopy.pause()
            STOP -> GroupCopy.stop()
            RESUME -> { getSystemService(NotificationManager::class.java).cancel(ID + 1); GroupCopy.resume() }
            else -> GroupCopy.resumeIfNeeded()   // também quando o sistema recria o serviço (START_STICKY)
        }
        if (wl == null) wl = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "baixartg:grupo").apply { setReferenceCounted(false); acquire(12 * 60 * 60 * 1000L) }
        scope.coroutineContext.cancelChildren()
        scope.launch {
            combine(GroupCopy.phase, GroupCopy.progress, GroupCopy.status, GroupCopy.busy) { a, b, c, d -> arrayOf<Any>(a, b, c, d) }
                .conflate().onEach { delay(1_000) }.flowOn(Dispatchers.Default).collect { arr ->
                    val ph = arr[0] as GroupCopy.Phase; val p = arr[1] as GroupCopy.Progress; val st = arr[2] as String; val busy = arr[3] as Boolean
                    val nm = getSystemService(NotificationManager::class.java)
                    val line = GroupCopyLogic.progressLine(p.batchNo, p.batchTotal, p.copied, p.total)
                    when (ph) {
                        GroupCopy.Phase.PREPARING, GroupCopy.Phase.RUNNING -> {
                            val txt = if (ph == GroupCopy.Phase.PREPARING) st else line + (if (p.eta.isNotBlank()) " • falta ${p.eta}" else "") +
                                (if (st.startsWith("Telegram pediu")) "\n$st" else "")
                            nm.notify(ID, notif(txt, p.total, p.copied + p.skipped + p.failed, false))
                        }
                        GroupCopy.Phase.IDLE -> { if (!busy) finish(null) }
                        else -> { if (!busy) finish(when (ph) {
                            GroupCopy.Phase.PAUSED -> "Pausado • $line"
                            GroupCopy.Phase.STOPPED -> "Parado • $line"
                            else -> st
                        }) }
                    }
                    Unit
                }
        }
        return START_STICKY
    }

    private fun finish(text: String?) {
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        if (text != null) {
            val b = Notification.Builder(this, WorkService.CHANNEL).setSmallIcon(R.drawable.ic_stat).setContentTitle("Salvar grupo inteiro")
                .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text)).setAutoCancel(true).setContentIntent(openIntent())
            if (GroupCopy.phase.value == GroupCopy.Phase.PAUSED || GroupCopy.phase.value == GroupCopy.Phase.ERROR)
                b.addAction(Notification.Action.Builder(null, "Continuar", PendingIntent.getService(this, 33, Intent(this, GroupCopyService::class.java).setAction(RESUME), PendingIntent.FLAG_IMMUTABLE)).build())
            getSystemService(NotificationManager::class.java).notify(ID + 1, b.build())
        }
        stopSelf()
    }

    override fun onTimeout(startId: Int) = timedOut()
    override fun onTimeout(startId: Int, fgsType: Int) = timedOut()
    private fun timedOut() {
        CrashLog.mark("salvar grupo: limite de tempo do serviço; parando o serviço (a cópia segue)")
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    private fun openIntent() = PendingIntent.getActivity(this, 34, Intent(this, MainActivity::class.java).putExtra("tab", "grupo"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun notif(text: String, max: Int, p: Int, paused: Boolean): Notification {
        val pause = PendingIntent.getService(this, 31, Intent(this, GroupCopyService::class.java).setAction(PAUSE), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 32, Intent(this, GroupCopyService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, WorkService.CHANNEL).setSmallIcon(R.drawable.ic_stat).setContentTitle("Salvar grupo inteiro").setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(!paused).setOnlyAlertOnce(true).setContentIntent(openIntent()).setProgress(max, p.coerceAtMost(max), max == 0)
            .addAction(Notification.Action.Builder(null, "Pausar", pause).build())
            .addAction(Notification.Action.Builder(null, "Parar", stop).build()).build()
    }

    override fun onDestroy() { scope.cancel(); wl?.let { if (it.isHeld) it.release() }; super.onDestroy() }

    companion object {
        const val ID = 37; const val PAUSE = "gc_pause"; const val STOP = "gc_stop"; const val RESUME = "gc_resume"
        fun start(c: Context) { try { c.startForegroundService(Intent(c, GroupCopyService::class.java)) } catch (_: Exception) {} }
    }
}
