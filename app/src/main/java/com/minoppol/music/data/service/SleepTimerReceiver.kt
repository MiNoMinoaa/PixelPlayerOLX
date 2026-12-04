package com.minoppol.music.data.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Process
import com.minoppol.music.data.preferences.UserPreferencesRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class SleepTimerReceiver : BroadcastReceiver() {

    @Inject
    lateinit var userPreferencesRepository: UserPreferencesRepository

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onReceive(context: Context, intent: Intent) {
        Timber.tag("SleepTimerReceiver").d("Sleep timer expired. Sending intent to MusicService")
        val isExitTimer = intent.action == MusicService.ACTION_EXIT_TIMER_EXPIRED
        val serviceAction = if (isExitTimer) {
            MusicService.ACTION_EXIT_TIMER_EXPIRED
        } else {
            MusicService.ACTION_SLEEP_TIMER_EXPIRED
        }
        val serviceIntent = Intent(context, MusicService::class.java).apply {
            action = serviceAction
        }
        var started = false
        try {
            context.startForegroundService(serviceIntent)
            started = true
        } catch (e: Exception) {
            Timber.tag("SleepTimerReceiver").e(e, "Failed to start service for sleep timer")
        }
        if (!started && isExitTimer) {
            performExitInReceiver()
        }
    }

    private fun performExitInReceiver() {
        val pendingResult = goAsync()
        Timber.tag("SleepTimerReceiver").d("Exit timer expired with service start denied. Exiting app")
        scope.launch {
            try {
                runCatching { userPreferencesRepository.setExitTimerMinutes(0) }
                runCatching { userPreferencesRepository.setExitTimerEndOfTrack(false) }
            } finally {
                pendingResult.finish()
                Process.killProcess(Process.myPid())
            }
        }
    }
}
