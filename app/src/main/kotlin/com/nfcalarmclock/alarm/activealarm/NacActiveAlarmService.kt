package com.nfcalarmclock.alarm.activealarm

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.PowerManager.WakeLock
import android.os.UserManager
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.lifecycleScope
import android.media.RingtoneManager
import com.nfcalarmclock.system.media.NacMedia
import androidx.media3.common.util.UnstableApi
import com.nfcalarmclock.BuildConfig
import com.nfcalarmclock.R
import com.nfcalarmclock.alarm.options.NacAlarmButton
import com.nfcalarmclock.alarm.NacAlarmRepository
import com.nfcalarmclock.alarm.db.NacAlarm
import com.nfcalarmclock.alarm.options.flashlight.NacFlashlight
import com.nfcalarmclock.alarm.options.dismissoptions.NacDismissEarlyService
import com.nfcalarmclock.alarm.options.missedalarm.NacMissedAlarmNotification
import com.nfcalarmclock.alarm.options.upcomingreminder.NacUpcomingReminderService
import com.nfcalarmclock.alarm.options.volume.NacVolumeManager
import com.nfcalarmclock.log.NacLog
import com.nfcalarmclock.nfc.NacDisableNfcJustScannedFlagService
import com.nfcalarmclock.nfc.toNfcIdList
import com.nfcalarmclock.shared.NacSharedPreferences
import com.nfcalarmclock.statistics.NacAlarmStatisticRepository
import com.nfcalarmclock.system.NacCalendar
import com.nfcalarmclock.system.NacLifecycleService
import com.nfcalarmclock.system.addAlarm
import com.nfcalarmclock.system.disableActivityAlias
import com.nfcalarmclock.system.enableActivityAlias
import com.nfcalarmclock.system.getAlarm
import com.nfcalarmclock.system.scheduler.NacScheduler
import com.nfcalarmclock.view.quickToast
import com.nfcalarmclock.widget.refreshAllWidgets
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar
import javax.inject.Inject

/**
 * Service to allow an alarm to be run.
 */
@UnstableApi
@AndroidEntryPoint
class NacActiveAlarmService
	: NacLifecycleService()
{

	/**
	 * Local binder class that can return the service.
	 */
	inner class NacLocalBinder
		: Binder()
	{

		/**
		 * Return this instance of this service so clients can call public methods.
		 */
		fun getService(): NacActiveAlarmService = this@NacActiveAlarmService

	}

	/**
	 * Alarm repository.
	 */
	@Inject
	lateinit var alarmRepository: NacAlarmRepository

	/**
	 * Statistic view model.
	 */
	@Inject
	lateinit var statisticRepository: NacAlarmStatisticRepository

	/**
	 * Binder given to clients.
	 */
	private val binder: NacLocalBinder = NacLocalBinder()

	/**
	 * Shared preferences.
	 */
	private val sharedPreferences: NacSharedPreferences by lazy { NacSharedPreferences(this) }

	/**
	 * Action of the intent that started the service.
	 */
	private var intentAction: String = ""

	/**
	 * Wakelock.
	 */
	private var wakeLock: WakeLock? = null

	/**
	 * Alarm.
	 */
	private var alarm: NacAlarm? = null

	/**
	 * Wakeup process that: plays music, vibrates the phone, etc.
	 */
	private var wakeupProcess: NacWakeupProcess? = null

	/**
	 * Delay the wakeup process to ensure that the activity is shown before playing
	 * audio.
	 */
	private val wakeupProcessDelayHandler: Handler by lazy { Handler(mainLooper) }

	/**
	 * Automatically dismiss the alarm in case it does not get dismissed.
	 */
	private val autoDismissHandler: Handler by lazy { Handler(mainLooper) }

	/**
	 * Automatically snooze the alarm, if desired by the user.
	 */
	private val autoSnoozeHandler: Handler by lazy { Handler(mainLooper) }

	/**
	 * Whether the alarm went unanswered and the backup ring is on, a plain alarm
	 * sound at a set volume, before the alarm is counted as missed (2.16).
	 */
	private var isBackupRinging: Boolean = false

	/**
	 * Time that the service was started, in milliseconds.
	 */
	private var startTime: Long = 0

	/**
	 * Whether the dawn is running, which is to say that the alarm screen is shown
	 * and lighting up, but the alarm itself has not gone off yet.
	 */
	var isInDawnPhase: Boolean = false
		private set

	/**
	 * Whether the dawn ran for this alarm. The alarm screen is then already shown,
	 * so its notification stays quiet when the alarm starts ringing: it has nothing
	 * left to announce.
	 */
	private var wasDawnRunning: Boolean = false

	/**
	 * Whether the notification is currently on the channel that shows a banner.
	 */
	private var isAlarmNotificationLoud: Boolean = false

	/**
	 * Time at which the dawn started. [Units: ms]
	 */
	private var dawnStartMillis: Long = 0

	/**
	 * Time at which the dawn ends, which is when the alarm goes off. [Units: ms]
	 */
	private var dawnAlarmAtMillis: Long = 0

	/**
	 * Ticks during the dawn, to fade the flashlight in.
	 */
	private val dawnHandler: Handler by lazy { Handler(mainLooper) }

	/**
	 * Flashlight, when it should fade in over the last minutes of the dawn.
	 */
	private var dawnFlashlight: NacFlashlight? = null

	/**
	 * How long before the alarm the flashlight starts to fade in. [Units: ms]
	 */
	private var dawnFlashlightLeadMillis: Long = 0

	/**
	 * Flag indicating that the flashlight of the dawn has been turned on.
	 */
	private var isDawnFlashlightOn: Boolean = false

	/**
	 * A volume key was pressed while the alarm rings: dismiss or snooze, as the
	 * alarm says.
	 *
	 * Two ways lead here. The alarm screen catches the key itself when it is on
	 * display, which works at the loudest and quietest volume and at once. The
	 * volume manager reads the volume once a second and remains for everything
	 * else, such as the alarm ringing while another app is on screen.
	 */
	private fun handleVolumeKeyPress(isUp: Boolean): Boolean
	{
		val currentAlarm = alarm ?: return false

		// Which buttons do what is chosen in Settings, General, for every alarm (2.02)
		val dismisses = NacAlarmButton.matchesVolume(sharedPreferences.dismissButton, isUp)
		val snoozes = NacAlarmButton.matchesVolume(sharedPreferences.snoozeButton, isUp)

		// Dismiss with a volume key
		if (dismisses)
		{
			// Unable to dismiss NFC alarm with volume press
			if (currentAlarm.shouldUseNfc)
			{
				NacLog.e("Unable to dismiss NFC alarm with a volume press")
				quickToast(this, R.string.error_message_unable_to_volume_dismiss_nfc_alarm)
			}
			// Dismiss regular alarm with volume press
			else
			{
				NacLog.i("Volume press to dismiss the alarm. up=$isUp")
				dismissAlarmService(this, currentAlarm)
			}

			return true
		}

		// Snooze with a volume key
		if (snoozes)
		{
			NacLog.i("Volume press to (attempt) snooze the alarm. up=$isUp")
			snoozeAlarmService(this, currentAlarm)
			return true
		}

		// This key does nothing for this alarm
		return false
	}

	/**
	 * The alarm screen caught a volume key.
	 *
	 * @return True if the key was used, in which case the screen swallows it and
	 *         the volume does not change. False during the sunrise, or when this
	 *         alarm does not use the volume keys, and the key does what it always
	 *         does.
	 */
	fun onVolumeKeyFromScreen(isUp: Boolean): Boolean
	{
		val currentAlarm = alarm ?: return false

		// Only once the alarm rings. The sunrise has no wakeup process yet
		if (wakeupProcess == null)
		{
			return false
		}

		if (!NacAlarmButton.usesVolume(sharedPreferences.dismissButton)
			&& !NacAlarmButton.usesVolume(sharedPreferences.snoozeButton))
		{
			return false
		}

		return handleVolumeKeyPress(isUp)
	}

	/**
	 * Whether this service still holds an alarm. It does not once the alarm is over,
	 * which a screen that outlived it has to know before asking anything of it.
	 */
	val hasAlarm: Boolean
		get() = (alarm != null)

	/**
	 * Attempt to snooze.
	 */
	fun attemptSnooze()
	{
		// Nothing left to snooze
		if (alarm == null)
		{
			NacLog.w("Asked to snooze, but there is no alarm any more")
			return
		}

		// Check if can snooze
		if (alarm!!.canSnooze)
		{
			snooze()
		}
		// Unable to snooze the alarm
		else
		{
			// Show a toast saying the alarm could not be snoozed
			lifecycleScope.launch {
				withContext(Dispatchers.Main)
				{
					NacLog.w("Unable to snooze alarm")
					quickToast(this@NacActiveAlarmService, R.string.error_message_snooze)
				}
			}
		}
	}

	/**
	 * Run cleanup.
	 */
	@UnstableApi
	private fun cleanup()
	{
		NacLog.i("Cleaning up active alarm service")

		// Clean the wakeup process
		wakeupProcess?.cleanup()

		// Cleanup the auto dismiss and snooze handler
		wakeupProcessDelayHandler.removeCallbacksAndMessages(null)
		autoDismissHandler.removeCallbacksAndMessages(null)
		autoSnoozeHandler.removeCallbacksAndMessages(null)

		// Cleanup the dawn
		stopDawnPhase()

		// Check if a wake lock is held
		if (wakeLock?.isHeld == true)
		{
			// Cleanup the wake lock
			wakeLock?.release()
		}

		// Clear the currently playing media in the shared preference
		sharedPreferences.currentPlayingAlarmMedia = ""
		sharedPreferences.isSelectedMediaForAlarmNotAvailable = false
	}

	/**
	 * Dismiss the alarm.
	 *
	 * This will finish the service.
	 */
	@UnstableApi
	fun dismiss(usedNfc: Boolean = false, wasMissed: Boolean = false)
	{
		// Nothing left to dismiss. It crashed the app when a screen that outlived
		// its alarm was swiped (28 Sept, 1.89)
		if (alarm == null)
		{
			NacLog.w("Asked to dismiss, but there is no alarm any more")
			return
		}

		// Update the alarm
		lifecycleScope.launch {

			NacLog.i("Dismissing active alarm service")

			// The alarm has not reached its own time yet. That happens when the dawn of
			// this very occurrence is what is being called off, or a snooze that was
			// taken during it: the sunrise starts ahead of the alarm, so the hour it is
			// set for is still to come.
			//
			// Dismissing such an alarm the ordinary way puts it straight back for the
			// very time it was meant to skip, and it rings minutes later. This is what
			// dismissing early is for, and it is what is done instead
			val now = System.currentTimeMillis()
			val nextCal = NacCalendar.getNextAlarmDay(alarm!!)
			val dawnLead = alarm!!.dawnDuration * 60 * 1000L
			val isStillAhead = alarm!!.shouldUseDawn
				&& (nextCal != null)
				&& (nextCal.timeInMillis > now)
				&& ((nextCal.timeInMillis - now) <= dawnLead)

			// Dismiss the alarm
			if (isStillAhead)
			{
				NacLog.i("The alarm had not rung yet, dismissing it early instead")
				alarm!!.dismissEarly()
			}
			else
			{
				alarm!!.dismiss()
			}

			// Check if the alarm missed and had to be dismissed via auto
			// dismiss
			if (wasMissed)
			{
				// Write the missed alarm to the statistics table
				statisticRepository.insertMissed(alarm)
			}
			// Alarm was dismissed normally
			else
			{
				// Write the dismissed alarm to the statistics table (used NFC)
				statisticRepository.insertDismissed(alarm, usedNfc)
			}

			// Delete the alarm after it is dismissed and cancel any subsequent alarms.
			// This will also write to the stats table
			if (alarm!!.shouldDeleteAfterDismissed)
			{
				NacLog.i("Deleting active alarm after dismiss")
				alarmRepository.delete(alarm!!)
				statisticRepository.insertDeleted(alarm)
				NacScheduler.cancel(this@NacActiveAlarmService, alarm!!)
			}
			// Update and reschedule the alarm
			else
			{
				alarmRepository.update(alarm!!)
				NacScheduler.update(this@NacActiveAlarmService, alarm!!)
			}

			// Save the next alarm
			saveNextAlarm()

			// Set the NFC just scanned flag
			sharedPreferences.wasNfcJustScannedToDismiss = usedNfc

			// Clear the dismiss early notification
			NacDismissEarlyService.stopService(this@NacActiveAlarmService, alarm)

			// Disable the NFC just scanned flag (after a delay)
			if (usedNfc)
			{
				NacDisableNfcJustScannedFlagService.startService(this@NacActiveAlarmService)
			}

			// Restart any other active alarm or stop the service
			restartOtherActiveAlarmOrStop(R.string.message_alarm_dismiss)

			// Refresh widgets
			val userManager = getSystemService(USER_SERVICE) as UserManager

			if (userManager.isUserUnlocked)
			{
				refreshAllWidgets(this@NacActiveAlarmService)
			}
			// Device is most likely locked so widgets are unavailable
			else
			{
				NacLog.w("Device is locked so cannot refresh widgets")
			}

		}
	}

	/**
	 * Check if a new service was started.
	 *
	 * @param intentAlarm An alarm from an intent.
	 * @param action The action from an intent.
	 *
	 * @return True if a new service was started, and False otherwise.
	 */
	private fun isNewServiceStarted(
		intentAlarm: NacAlarm?,
		action: String
	): Boolean
	{
		return ((alarm != null)
			&& (intentAlarm != null)
			&& (action == ACTION_START_SERVICE))
	}

	/**
	 * Service is binding.
	 */
	override fun onBind(intent: Intent): IBinder
	{
		// Super
		super.onBind(intent)

		NacLog.i("Binding the active alarm service")

		return binder
	}

	/**
	 * Called when the service is created.
	 */
	@UnstableApi
	override fun onCreate()
	{
		// Super
		super.onCreate()

		NacLog.i("Creating the active alarm service")

		// Enable the activity alias so that tapping an NFC tag will open the main
		// activity
		enableActivityAlias(this)

		// Set the previous app version as the current version, if it is not set
		if (sharedPreferences.previousAppVersion.isEmpty())
		{
			sharedPreferences.previousAppVersion = BuildConfig.VERSION_NAME
		}
	}

	/**
	 * Called when the service is destroyed.
	 */
	@UnstableApi
	override fun onDestroy()
	{
		// Super
		super.onDestroy()

		NacLog.i("Destroying the active alarm service")

		// Disable the activity alias so that tapping an NFC tag will not do anything
		disableActivityAlias(this)

		// Skip the service, so just run the cleanup and return
		if (intentAction == ACTION_SKIP_SERVICE)
		{
			cleanup()
			return
		}

		//// Stop the alarm activity
		//NacActiveAlarmActivity.stopAlarmActivity(this)

		// Set the alarm as not active and update the alarm
		lifecycleScope.launch {
			if (alarm != null)
			{
				alarm!!.isActive = false
				alarmRepository.update(alarm!!)
			}
		}

		// Cleanup everything
		cleanup()
	}

	/**
	 * Called when the service is started.
	 */
	@UnstableApi
	override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int
	{
		// Super
		super.onStartCommand(intent, flags, startId)

		NacLog.i("Starting the active alarm service")

		// The alarm screen is on display. Only the notification changes, so this is
		// handled before anything else: the service must not set itself up again, and
		// above all must not post the notification on the loud channel on the way
		if (intent?.action == ACTION_ALARM_SCREEN_SHOWN)
		{
			quietenActiveAlarmNotification()
			return START_STICKY
		}

		// Setup the service
		setupActiveAlarmService(intent)

		// Setup the service and disable any reminder notification that may be present
		// when NOT skipping this alarm
		if (intentAction != ACTION_SKIP_SERVICE)
		{
			// Show active alarm notification. Not for the dawn: it posts one of its
			// own, with a full screen intent, a few lines below. Posting a plain one
			// first would make that one an update to a notification already on screen,
			// and a full screen intent that arrives as an update may never fire
			if (intentAction != ACTION_START_DAWN)
			{
				showActiveAlarmNotification()
			}

			// Clear the upcoming reminder notification
			NacUpcomingReminderService.stopService(this, alarm)
		}

		NacLog.i("Preparing active alarm service. Action=$intentAction")

		// Check the intent action
		when (intentAction)
		{

			// Alarms are equal. Start the alarm activity
			ACTION_EQUAL_ALARMS ->
			{
				NacActiveAlarmActivity.startAlarmActivity(this, alarm!!)
				return START_STICKY

			}

			// Legacy check to see if the alarm should be skipped
			ACTION_SKIP_SERVICE ->
			{
				// Show the skip notification
				showSkipAlarmNotification()

				lifecycleScope.launch {

					NacLog.i("Skipping alarm")

					// Skip the alarm
					alarm!!.skipAlarm()
					alarmRepository.update(alarm!!)
					NacScheduler.update(this@NacActiveAlarmService, alarm!!)

					// Stop the service
					super.stopSelf()

				}

				return START_NOT_STICKY
			}

			// Start the service
			ACTION_START_SERVICE ->
			{
				startActiveAlarmService()
				return START_STICKY
			}

			// Start the dawn, which shows the alarm screen ahead of time, in silence,
			// and lights it up
			ACTION_START_DAWN ->
			{
				startDawnPhase(intent?.getLongExtra(EXTRA_DAWN_ALARM_AT, 0L) ?: 0L)
				return START_STICKY
			}

			// Stop the service
			ACTION_STOP_SERVICE -> stopThisService()

			// Dismiss
			ACTION_DISMISS_ALARM -> dismiss()

			// Dismiss with NFC
			ACTION_DISMISS_ALARM_WITH_NFC -> dismiss(usedNfc = true)

			// Snooze
			ACTION_SNOOZE_ALARM -> attemptSnooze()

			// The default case if things go wrong
			else -> stopThisService()

		}

		return START_NOT_STICKY
	}

	/**
	 * Restart any other active alarm that may be set, or show a toast and stop the
	 * service.
	 */
	private suspend fun restartOtherActiveAlarmOrStop(messageId: Int)
	{
		// Try and find an active alarm, ordered by the one that has been active the
		// longest
		val activeAlarm = alarmRepository.getActiveAlarm()

		// Active alarm was found
		if (activeAlarm != null)
		{
			NacLog.i("Restarting active alarm service with another alarm")

			// Start the alarm service for the active alarm
			startAlarmService(this, activeAlarm)
		}
		// No other active alarm
		else
		{
			// Show toast that the alarm was snoozed/dismissed and stop the service
			withContext(Dispatchers.Main) {
				NacLog.i("No other active alarms. Stopping service")
				quickToast(this@NacActiveAlarmService, messageId)
				stopThisService()
			}
		}
	}

	/**
	 * Save the next alarm.
	 *
	 * This will only do something if the shared preference to do so is set.
	 */
	private suspend fun saveNextAlarm(snoozeCal: Calendar? = null)
	{
		// Check if should save the app's next alarm or if any system alarm is used
		if (sharedPreferences.appShouldSaveNextAlarm)
		{
			// Save the next alarm information
			val allAlarms = alarmRepository.getAllAlarms()
			sharedPreferences.saveNextAlarm(allAlarms, snoozeCal = snoozeCal)
		}
	}

	/**
	 * Setup the service by getting the action, setting up the alarm, and showing the
	 * notification.
	 */
	@UnstableApi
	private fun setupActiveAlarmService(intent: Intent?)
	{
		// Set the intent action
		intentAction = intent?.action ?: ""

		// Attempt to get the alarm from the intent
		val intentAlarm = intent?.getAlarm()

		// The dawn is running and the alarm is now going off. This is not the same
		// alarm being started twice: the dawn phase simply gives way to the alarm
		// itself, so let it through instead of treating it as a duplicate
		if (isInDawnPhase && (intentAction == ACTION_START_SERVICE))
		{
			NacLog.i("Dawn is over, the alarm is taking over")

			stopDawnPhase()

			if (intentAlarm != null)
			{
				alarm = intentAlarm
			}

			return
		}

		// New service was started
		if (isNewServiceStarted(intentAlarm, intentAction))
		{
			// Alarms are equal. Set the action to indicate this
			if (intentAlarm!! == alarm)
			{
				intentAction = ACTION_EQUAL_ALARMS
				return
			}
			// Update the active time of the current alarm
			else
			{
				updateTimeActiveOfCurrentAlarm()
			}
		}

		// Set the new alarms for this service
		if (intentAlarm != null)
		{
			alarm = intentAlarm
		}

		// No alarm found, so set the action to stop the service
		if (alarm == null)
		{
			NacLog.w("Unable to find alarm in active alarm service intent")
			intentAction = ACTION_STOP_SERVICE
		}
	}

	/**
	 * Show the notification.
	 *
	 * Note: This can still be run with a null alarm.
	 */
	private fun showActiveAlarmNotification()
	{
		// Create the active alarm notification. During the dawn it is kept quiet, so
		// that no banner comes across the top of the screen that the dawn is lighting.
		// The dawn posts one of its own, with a full screen intent, once it knows when
		// it starts and when it ends
		val isQuiet = (intentAction == ACTION_START_DAWN) || wasDawnRunning
		val notification = NacActiveAlarmNotification(this, alarm, isSilenced = isQuiet)

		isAlarmNotificationLoud = !isQuiet

		// Start the service in the foreground
		showForegroundNotification {
			startForeground(notification.id, notification.build())
		}

		NacLog.i("Showing active alarm notification in active alarm service")
	}

	/**
	 * Show the notification of the dawn, which carries the sunrise as a full screen
	 * intent.
	 */
	private fun showDawnNotification()
	{
		val notification = NacActiveAlarmNotification(this, alarm, isDawn = true,
			dawnStartMillis = dawnStartMillis, dawnAlarmAtMillis = dawnAlarmAtMillis)

		isAlarmNotificationLoud = true

		showForegroundNotification {
			startForeground(notification.id, notification.build())
		}

		NacLog.i("Showing the dawn notification, with its full screen intent")
	}

	/**
	 * Put the notification back on the quiet channel, now that the alarm screen is
	 * on display.
	 *
	 * The notification itself cannot go away: this is a foreground service, and
	 * Android requires one. It has to be posted on a channel of high importance so
	 * that Android opens the alarm screen by itself when the phone is locked or
	 * asleep. When the screen is already on, however, Android shows a banner across
	 * the top instead of opening anything, right over the alarm screen. Once that
	 * screen is up there is nothing left for the banner to announce, so the same
	 * notification is posted again on the quiet channel, which takes it away.
	 */
	private fun quietenActiveAlarmNotification()
	{
		// There is nothing showing
		if (!isAlarmNotificationLoud)
		{
			return
		}

		isAlarmNotificationLoud = false

		val notification = NacActiveAlarmNotification(this, alarm, isSilenced = true)

		showForegroundNotification {
			startForeground(notification.id, notification.build())
		}

		NacLog.i("Active alarm notification put back on the quiet channel")
	}

	/**
	 * Show the notification when an alarm is skipped.
	 */
	private fun showSkipAlarmNotification()
	{
		// Create the active alarm notification
		val notification = NacSkipAlarmNotification(this, alarm)

		// Start the service in the foreground
		showForegroundNotification {
			startForeground(notification.id, notification.build())
		}

		NacLog.i("Showing skip alarm notification in active alarm service")
	}

	/**
	 * Snooze the alarm.
	 *
	 * This will finish the service.
	 */
	@UnstableApi
	private fun snooze()
	{
		// A snooze during the dawn comes before the alarm has rung. It moves the alarm
		// later than the time it was set for, counted from that time and not from now:
		// counted from now, a 5 minute snooze taken 8 minutes ahead brought the alarm
		// forward, and its dawn, already late, started again a few seconds later (2.13)
		val now = System.currentTimeMillis()
		val isDuringDawn = isInDawnPhase && (dawnAlarmAtMillis > now)
		val fromMillis = if (isDuringDawn) dawnAlarmAtMillis else now

		lifecycleScope.launch {

			// Snooze the alarm and get the next time to run the alarm again
			val cal = alarm!!.snooze(fromMillis)

			// Update the time the alarm was active
			alarm!!.timeActive += System.currentTimeMillis() - startTime

			NacLog.i("Snoozing the active alarm service: id=${alarm!!.id} | timeActive=${alarm!!.timeActive}")

			// Update the alarm, write to the stats table, and reschedule the alarm
			alarmRepository.update(alarm!!)
			statisticRepository.insertSnoozed(alarm, alarm!!.snoozeDuration.toLong())
			NacScheduler.update(this@NacActiveAlarmService, alarm!!, cal,
				isSnoozedDuringDawn = isDuringDawn)

			// Save the next alarm
			saveNextAlarm(snoozeCal = cal)

			// Set flag to refresh the main activity
			sharedPreferences.shouldRefreshMainActivity = true

			// Restart any other active alarm or stop the service
			restartOtherActiveAlarmOrStop(R.string.message_alarm_snooze)

			// Refresh widgets
			val userManager = getSystemService(USER_SERVICE) as UserManager

			if (userManager.isUserUnlocked)
			{
				refreshAllWidgets(this@NacActiveAlarmService)
			}
			// Device is most likely locked so widgets are unavailable
			else
			{
				NacLog.w("Device is locked so cannot refresh widgets")
			}

		}
	}

	/**
	 * Start the service.
	 */
	/**
	 * Start the dawn.
	 *
	 * The alarm screen is shown ahead of time and lights up, but nothing is played
	 * and nothing vibrates. The alarm itself is left alone: it is still scheduled,
	 * and when it goes off this service is started again with ACTION_START_SERVICE,
	 * which ends the dawn and rings the alarm on the very same screen.
	 *
	 * @param alarmAtMillis Time at which the alarm will go off.
	 */
	@UnstableApi
	private fun startDawnPhase(alarmAtMillis: Long)
	{
		val now = System.currentTimeMillis()
		val duration = alarm!!.dawnDuration*60*1000L
		val endMillis = if (alarmAtMillis > now) alarmAtMillis else (now + duration)

		NacLog.i("Starting the dawn. It ends in ${(endMillis-now)/1000} sec")

		// Cleanup any resources
		cleanup()

		isInDawnPhase = true
		wasDawnRunning = true
		dawnStartMillis = now
		dawnAlarmAtMillis = endMillis

		// Keep the processor awake until the alarm has gone off and been dealt with
		val timeoutSec = ((endMillis-now)/1000L).toInt() + alarm!!.autoDismissTime

		wakeLock = acquireWakeLock(timeoutSec, WAKELOCK_TAG)

		// Post the notification of the dawn before opening anything. It is silent but
		// of high importance, which lets it carry a full screen intent: that is what
		// puts the sunrise on a locked screen when starting an activity straight from
		// here is refused, which is what Android does to an app in the background that
		// may not draw over other apps
		showDawnNotification()

		// Show the alarm screen, which knows how to light itself up. When the launch
		// is refused, the full screen intent above is what opens it instead
		NacActiveAlarmActivity.startAlarmActivity(this, alarm, dawnStartMillis,
			dawnAlarmAtMillis)

		// Setup the flashlight, when it should fade in before the alarm. It can never
		// start before the dawn itself does
		val lead = alarm!!.dawnFlashlightLead*60*1000L

		if (lead > 0)
		{
			dawnFlashlightLeadMillis = lead.coerceAtMost(endMillis - now)
			dawnFlashlight = NacFlashlight(this)

			dawnHandler.post(dawnFlashlightTick)
		}
	}

	/**
	 * Runnable that fades the flashlight in over the last minutes of the dawn.
	 */
	private val dawnFlashlightTick: Runnable = Runnable { updateDawnFlashlight() }

	/**
	 * Fade the flashlight in over the last minutes of the dawn.
	 */
	private fun updateDawnFlashlight()
	{
		val torch = dawnFlashlight ?: return
		val remaining = dawnAlarmAtMillis - System.currentTimeMillis()

		// Only fade in over the last minutes
		if (remaining <= dawnFlashlightLeadMillis)
		{
			val fraction = (1f - remaining/dawnFlashlightLeadMillis.toFloat()).coerceIn(0f, 1f)
			val level = (fraction*torch.maxLevel).toInt().coerceIn(torch.minLevel, torch.maxLevel)

			// Turn the flashlight on the first time round, then only change its
			// strength. On a device that cannot vary the strength, this simply turns
			// it on
			if (!isDawnFlashlightOn)
			{
				torch.strengthLevel = level
				torch.turnOn()

				isDawnFlashlightOn = true
			}
			else
			{
				torch.changeStrengthLevel(level)
			}
		}

		// Keep going until the alarm goes off
		if (remaining > 0)
		{
			dawnHandler.postDelayed(dawnFlashlightTick, DAWN_TICK_MILLIS)
		}
	}

	/**
	 * Stop the dawn, and turn the flashlight off if it was on.
	 *
	 * The flashlight is handed back to the alarm, which has an option of its own for
	 * it.
	 */
	private fun stopDawnPhase()
	{
		isInDawnPhase = false

		dawnHandler.removeCallbacksAndMessages(null)

		if (isDawnFlashlightOn)
		{
			dawnFlashlight?.cleanup()

			isDawnFlashlightOn = false
		}

		dawnFlashlight = null
	}

	@UnstableApi
	private fun startActiveAlarmService()
	{
		// Cleanup any resources
		cleanup()

		// Acquire the wakelock
		wakeLock = acquireWakeLock(alarm!!.autoDismissTime, WAKELOCK_TAG)

		NacLog.i("Starting active alarm activity from the service")

		// Start the alarm activity
		NacActiveAlarmActivity.startAlarmActivity(this, alarm!!)

		// Wait for auto dismiss and auto snooze
		waitForAutoDismiss()
		waitForAutoSnooze()

		// Start the wakeup process
		startWakeupProcess()

		// Set the active flag and reset the skip flag, then update the alarm
		lifecycleScope.launch {
			alarm!!.isActive = true
			alarm!!.shouldSkipNextAlarm = false

			alarmRepository.update(alarm!!)
		}

		// Alarm live data observer
		alarmRepository.findAlarmLiveData(alarm!!.id).observe(this) { a ->
			if (a?.currentNfcTagsNeededToDismiss?.isNotEmpty() == true)
			{
				NacLog.i("Updating current nfc tags: ${a.currentNfcTagsNeededToDismiss.toNfcIdList().size}")
				alarm!!.currentNfcTagsNeededToDismiss = a.currentNfcTagsNeededToDismiss
			}
		}

	}

	/**
	 * Start the wakeup process.
	 *
	 * @param ringAlarm What to ring: the alarm, or the backup ring made from it.
	 */
	private fun startWakeupProcess(ringAlarm: NacAlarm = alarm!!, shouldForceVibrate: Boolean = false)
	{
		// Create the wakeup process
		wakeupProcess = NacWakeupProcess(this, ringAlarm, shouldForceVibrate)

		// Add a volume key press listener so that the volume keys can dismiss/snooze the alarm
		if (NacAlarmButton.usesVolume(sharedPreferences.dismissButton)
			|| NacAlarmButton.usesVolume(sharedPreferences.snoozeButton))
		{
			wakeupProcess!!.volumeManager.onVolumeKeyPressListener = NacVolumeManager.OnVolumeKeyPressListener { _, isUp ->
				handleVolumeKeyPress(isUp)
			}
		}

		// Start the wakeup process after a delay of 1 sec. With Android 15, possibly
		// earlier versions as well, need to ensure that the activity is in focus before
		// trying to request audio focus, otherwise any media or TTS will fail
		wakeupProcessDelayHandler.postDelayed({
			NacLog.i("Starting the wakeup process from the active alarm service")
			wakeupProcess!!.start()
		}, 1000)
	}

	/**
	 * Update the active time of the current alarm.
	 */
	private fun updateTimeActiveOfCurrentAlarm()
	{
		val currentStartTime = startTime
		val currentAlarm = alarm!!

		lifecycleScope.launch {

			// Check if the service has started
			if (currentStartTime != 0L)
			{
				// Set the time that the alarm was active. Do not set the
				// alarm as inactive though because then it will not go off
				// again. It should go off again because the alarm has not
				// been finished being interacted with
				currentAlarm.timeActive += System.currentTimeMillis() - currentStartTime

				// Update the alarm
				alarmRepository.update(currentAlarm)
			}

		}
	}

	/**
	 * Wait in the background until the activity needs to auto dismiss the
	 * alarm.
	 *
	 * Auto dismiss a bit early to avoid the race condition between a new alarm
	 * starting at the same time that the alarm will auto-dismiss.
	 */
	@UnstableApi
	private fun waitForAutoDismiss()
	{
		// Set the start time
		startTime = System.currentTimeMillis()

		// Check if should not auto dismiss
		if (!alarm!!.shouldAutoDismiss || (alarm!!.autoDismissTime == 0))
		{
			return
		}

		// Amount of time until the alarm is automatically dismissed
		val delay = alarm!!.autoDismissTime*1000L - alarm!!.timeActive - 750

		// Automatically dismiss the alarm
		autoDismissHandler.postDelayed({ onAutoDismiss() }, delay)
	}

	/**
	 * Nobody answered the alarm in time.
	 *
	 * With the backup ring on, the alarm first rings once more, with a plain alarm
	 * sound at a set volume, as long as a normal ring lasts. Only after that is it
	 * counted as missed (2.16).
	 */
	@UnstableApi
	private fun onAutoDismiss()
	{
		if (!isBackupRinging && sharedPreferences.shouldUseBackupRing)
		{
			startBackupRing()
			return
		}

		run {

			// Show the missed alarm notification
			if (sharedPreferences.missedAlarmNotification)
			{
				// Create the missed alarm notification
				val notification = NacMissedAlarmNotification(
					this@NacActiveAlarmService, alarm!!)

				// Show the notification
				if ((Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU)
					|| (ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
						== PackageManager.PERMISSION_GRANTED))
				{
					val notificationManager = NotificationManagerCompat.from(this)
					notificationManager.notify(notification.id, notification.build())
				}
			}

			NacLog.i("Auto dismiss the active alarm service")

			// Auto dismiss the alarm. This will stop the service
			dismiss(wasMissed = true)

		}
	}

	/**
	 * Ring the backup: the alarm went unanswered, its snoozes included (2.16).
	 *
	 * The alarm screen stays as it is. Only what rings changes: the default alarm
	 * sound of the phone, at BACKUP_RING_VOLUME %, without voice, gradual volume or
	 * the music of the alarm, which may be what was too quiet to wake anyone. The
	 * phone always vibrates, even if the alarm does not, and it lasts one minute.
	 * Dismissing it is an ordinary dismiss; letting it run out is a missed alarm.
	 */
	@UnstableApi
	private fun startBackupRing()
	{
		val currentAlarm = alarm ?: return

		NacLog.i("Alarm unanswered: starting the backup ring")
		isBackupRinging = true

		// Stop what rings now, and give the stream its volume back
		wakeupProcessDelayHandler.removeCallbacksAndMessages(null)
		autoSnoozeHandler.removeCallbacksAndMessages(null)
		wakeupProcess?.cleanup()

		// What the backup rings. The alarm itself is not changed, nor saved
		val backup = currentAlarm.copy()

		backup.id = currentAlarm.id

		val ringtone = findBackupRingtone()

		if (ringtone.isNotEmpty())
		{
			backup.mediaPath = ringtone
			backup.mediaType = NacMedia.TYPE_RINGTONE
			backup.mediaArtist = ""
			backup.mediaTitle = ""
			backup.shouldShuffleMedia = false
			backup.shouldRecursivelyPlayMedia = false
		}

		backup.volume = BACKUP_RING_VOLUME
		backup.shouldGraduallyIncreaseVolume = false
		backup.shouldRestrictVolume = false
		backup.shouldSayCurrentTime = false
		backup.shouldSayName = false
		backup.shouldUseTtsForReminder = false

		// Always vibrate, with the pattern of the alarm if it has one that can be felt
		backup.shouldVibrate = true

		if (backup.vibrateDuration <= 0)
		{
			backup.shouldVibratePattern = false
			backup.vibrateDuration = BACKUP_RING_VIBRATE_MILLIS
			backup.vibrateWaitTime = BACKUP_RING_VIBRATE_MILLIS
		}

		// Keep the phone awake for this ring too
		if (wakeLock?.isHeld == true)
		{
			wakeLock?.release()
		}

		val seconds = BACKUP_RING_SECONDS

		wakeLock = acquireWakeLock(seconds, WAKELOCK_TAG)

		// Ring, and count the alarm as missed if this goes unanswered too
		startWakeupProcess(backup, shouldForceVibrate = true)
		autoDismissHandler.postDelayed({ onAutoDismiss() }, seconds*1000L)
	}

	/**
	 * The sound of the backup ring: the default alarm sound of the phone, else the
	 * first alarm sound it has, else nothing, and the alarm keeps its own.
	 */
	private fun findBackupRingtone(): String
	{
		return try
		{
			RingtoneManager.getActualDefaultRingtoneUri(this, RingtoneManager.TYPE_ALARM)
				?.toString()
				?.takeIf { it.isNotEmpty() }
				?: NacMedia.getRingtones(this).values.firstOrNull { it.isNotEmpty() }
				?: ""
		}
		catch (e: Exception)
		{
			NacLog.e("No alarm sound found for the backup ring", throwable = e)
			""
		}
	}

	/**
	 * Wait in the background until the activity needs to auto snooze the
	 * alarm.
	 *
	 * Auto snooze a bit early to avoid the race condition between a new alarm
	 * starting at the same time that the alarm will auto-snooze.
	 */
	@UnstableApi
	private fun waitForAutoSnooze()
	{
		// Check if should not auto snooze or cannot snooze
		if (!alarm!!.shouldAutoSnooze || !alarm!!.canSnooze || (alarm!!.autoSnoozeTime == 0))
		{
			return
		}

		// Amount of time until the alarm is automatically snoozed
		val delay = alarm!!.autoSnoozeTime*1000L - 750

		// Automatically snooze the alarm
		autoSnoozeHandler.postDelayed({
			NacLog.i("Auto snoozing the active alarm service")
			snooze()
		}, delay)
	}

	companion object
	{

		/**
		 * Action to start the service.
		 */
		const val ACTION_START_SERVICE = "com.nfcalarmclock.ACTION_START_SERVICE"

		/**
		 * Action telling the service that the alarm screen is on display, so that the
		 * notification can stop shouting.
		 */
		const val ACTION_ALARM_SCREEN_SHOWN = "com.nfcalarmclock.ACTION_ALARM_SCREEN_SHOWN"

		/**
		 * Action to start the dawn, ahead of the alarm.
		 */
		const val ACTION_START_DAWN = "com.nfcalarmclock.ACTION_START_DAWN"

		/**
		 * Extra holding the time at which the alarm will go off, used by the dawn.
		 */
		const val EXTRA_DAWN_ALARM_AT = "com.nfcalarmclock.DAWN_ALARM_AT"

		/**
		 * How often the dawn ticks, to fade the flashlight in. [Units: ms]
		 */
		private const val DAWN_TICK_MILLIS = 2000L

		/**
		 * Action to stop the service.
		 */
		const val ACTION_STOP_SERVICE = "com.nfcalarmclock.ACTION_STOP_SERVICE"

		/**
		 * Action to skip the service.
		 */
		const val ACTION_SKIP_SERVICE = "com.nfcalarmclock.ACTION_SKIP_SERVICE"

		/**
		 * Action to dismiss the alarm.
		 */
		const val ACTION_DISMISS_ALARM = "com.nfcalarmclock.ACTION_DISMISS_ALARM"

		/**
		 * Action to dismiss the alarm with NFC.
		 */
		const val ACTION_DISMISS_ALARM_WITH_NFC = "com.nfcalarmclock.ACTION_DISMISS_ALARM_WITH_NFC"

		/**
		 * Action to snooze the alarm.
		 */
		const val ACTION_SNOOZE_ALARM = "com.nfcalarmclock.ACTION_SNOOZE_ALARM"

		/**
		 * Action to do when alarms are equal. This is to say when the service
		 * is started with the same alarm.
		 */
		private const val ACTION_EQUAL_ALARMS = "com.nfcalarmclock.ACTION_EQUAL_ALARMS"

		/**
		 * Volume of the backup ring. [Units: %]
		 */
		private const val BACKUP_RING_VOLUME = 30

		/**
		 * How long the backup ring lasts. [Units: sec]
		 */
		private const val BACKUP_RING_SECONDS = 60

		/**
		 * Vibration of the backup ring when the alarm has none set. [Units: ms]
		 */
		private const val BACKUP_RING_VIBRATE_MILLIS = 500L

		/**
		 * Tag for the wakelock.
		 */
		const val WAKELOCK_TAG = "NFC Alarm Clock:NacActiveAlarmService"

		/**
		 * Dismiss the service for the given alarm.
		 */
		fun dismissAlarmService(context: Context, alarm: NacAlarm?)
		{
			// TODO: If there are crashes due to foreground, maybe this is causing it?
			// Create an intent with the alarm service
			val intent = getDismissIntent(context, alarm)

			// Start the service. This will not be a foreground service so do
			// not need to call startForegroundService()
			context.startService(intent)
		}

		/**
		 * Get an intent that will be used to dismiss the foreground alarm
		 * service.
		 *
		 * @return An intent that will be used to dismiss the foreground alarm
		 *         service.
		 */
		fun getDismissIntent(context: Context, alarm: NacAlarm?): Intent
		{
			// Create the intent with the alarm service
			return Intent(ACTION_DISMISS_ALARM, null, context, NacActiveAlarmService::class.java)
				.addAlarm(alarm)
		}

		/**
		 * Create an intent that will be used to skip the alarm service.
		 *
		 * @param context A context.
		 * @param alarm   An alarm.
		 *
		 * @return The service intent.
		 */
		fun getSkipIntent(context: Context, alarm: NacAlarm?): Intent
		{
			// Create an intent with the alarm service
			return Intent(ACTION_SKIP_SERVICE, null, context, NacActiveAlarmService::class.java)
				.addAlarm(alarm)
		}

		/**
		 * Get an intent that will be used to snooze the foreground alarm
		 * service.
		 *
		 * @return An intent that will be used to snooze the foreground alarm
		 *         service.
		 */
		fun getSnoozeIntent(context: Context?, alarm: NacAlarm?): Intent
		{
			// Create the intent with the alarm service
			return Intent(ACTION_SNOOZE_ALARM, null, context, NacActiveAlarmService::class.java)
				.addAlarm(alarm)
		}

		/**
		 * Create an intent that will be used to start the foreground alarm
		 * service.
		 *
		 * @param context A context.
		 * @param alarm   An alarm.
		 *
		 * @return The Foreground service intent.
		 */
		fun getStartIntent(context: Context, alarm: NacAlarm?): Intent
		{
			// Create an intent with the alarm service
			return Intent(ACTION_START_SERVICE, null, context, NacActiveAlarmService::class.java)
				.addAlarm(alarm)
		}

		/**
		 * Create an intent that will be used to start the dawn, ahead of the alarm.
		 *
		 * @param context A context.
		 * @param alarm An alarm.
		 * @param alarmAtMillis Time at which the alarm will go off.
		 *
		 * @return The foreground service intent.
		 */
		fun getDawnIntent(context: Context, alarm: NacAlarm?, alarmAtMillis: Long = 0L): Intent
		{
			// Create an intent with the alarm service
			return Intent(ACTION_START_DAWN, null, context, NacActiveAlarmService::class.java)
				.addAlarm(alarm)
				.putExtra(EXTRA_DAWN_ALARM_AT, alarmAtMillis)
		}

		/**
		 * Snooze the alarm service for the given alarm.
		 */
		fun snoozeAlarmService(context: Context, alarm: NacAlarm?)
		{
			// Create an intent with the alarm activity
			val intent = getSnoozeIntent(context, alarm)

			// Start the service. This will not be a foreground service so do
			// not need to call startForegroundService()
			context.startService(intent)
		}

		/**
		 * Start the foreground service.
		 */
		fun startAlarmService(context: Context, alarm: NacAlarm?)
		{
			// Create the intent
			val intent = getStartIntent(context, alarm)

			// Check if the API >= 26
			//
			// Note: Skipped alarms will use the normal startService() since they will stop the
			// service immediately and won't need to be in the foreground
			if ((Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) && (alarm?.shouldSkipNextAlarm != true))
			{
				// Start the foreground service
				context.startForegroundService(intent)
			}
			// API is < 26
			else
			{
				// Start the service
				context.startService(intent)
			}
		}

	}

}