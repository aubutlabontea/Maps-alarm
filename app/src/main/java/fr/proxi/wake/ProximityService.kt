package fr.proxi.wake

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.RingtoneManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

class ProximityService : Service(), LocationListener {
    private lateinit var locationManager: LocationManager
    private var destinationLatitude = 0.0
    private var destinationLongitude = 0.0
    private var radiusMeters = 2_000
    private var trackingProviders = emptySet<String>()
    private var alertTriggered = false
    private var headphonesOnly = false
    private var alertPlayer: MediaPlayer? = null

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        createNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopTracking()
            ACTION_DISMISS -> dismissArrivalAlert()
            ACTION_START -> {
                destinationLatitude = intent.getDoubleExtra(EXTRA_LATITUDE, Double.NaN)
                destinationLongitude = intent.getDoubleExtra(EXTRA_LONGITUDE, Double.NaN)
                radiusMeters = intent.getIntExtra(EXTRA_RADIUS, 2_000).coerceIn(100, 100_000)
                headphonesOnly = intent.getBooleanExtra(EXTRA_HEADPHONES_ONLY, false)
                if (destinationLatitude.isNaN() || destinationLongitude.isNaN() ||
                    destinationLatitude !in -90.0..90.0 || destinationLongitude !in -180.0..180.0
                ) {
                    stopTracking()
                    return START_NOT_STICKY
                }
                alertTriggered = false
                beginTracking()
            }
        }
        return START_NOT_STICKY
    }

    private fun beginTracking() {
        val notification = buildTrackingNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            stopTracking()
            return
        }

        try {
            val enabledProviders = locationManager.getProviders(true)
                .filter { it == LocationManager.GPS_PROVIDER || it == LocationManager.NETWORK_PROVIDER }
                .toSet()
            if (enabledProviders.isEmpty()) {
                updateTrackingNotification("Activez la localisation de votre téléphone pour commencer.")
                stopTracking()
                return
            }

            trackingProviders = enabledProviders
            enabledProviders.forEach { provider ->
                locationManager.requestLocationUpdates(
                    provider,
                    LOCATION_INTERVAL_MS,
                    MIN_DISTANCE_METERS,
                    this,
                    Looper.getMainLooper()
                )
            }
            broadcastTrackingState(true)

            val now = System.currentTimeMillis()
            enabledProviders.forEach { provider ->
                val lastKnown = locationManager.getLastKnownLocation(provider)
                if (lastKnown != null && now - lastKnown.time <= MAX_CACHED_LOCATION_AGE_MS) {
                    onLocationChanged(lastKnown)
                }
            }
        } catch (exception: SecurityException) {
            stopTracking()
        } catch (exception: IllegalArgumentException) {
            stopTracking()
        }
    }

    override fun onLocationChanged(location: Location) {
        if (alertTriggered) return
        val results = FloatArray(1)
        Location.distanceBetween(
            location.latitude,
            location.longitude,
            destinationLatitude,
            destinationLongitude,
            results
        )
        val remainingMeters = results[0]
        if (remainingMeters <= radiusMeters) {
            alertTriggered = true
            triggerArrivalAlert()
            return
        }
        updateTrackingNotification("Distance restante : ${formatDistance(remainingMeters.toInt())}")
    }

    @Deprecated("Deprecated in Android API")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    override fun onProviderEnabled(provider: String) = Unit

    override fun onProviderDisabled(provider: String) {
        if (provider in trackingProviders) {
            val stillEnabled = trackingProviders.any { locationManager.isProviderEnabled(it) }
            if (!stillEnabled) {
                updateTrackingNotification("Localisation désactivée. Réactivez-la pour reprendre le suivi.")
                stopTracking()
            }
        }
    }

    private fun triggerArrivalAlert() {
        val notification = Notification.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("Vous approchez de votre destination")
            .setContentText("Vous êtes dans le rayon de ${formatDistance(radiusMeters)}.")
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(appPendingIntent())
            .addAction(
                Notification.Action.Builder(
                    null,
                    "Arrêter l'alarme",
                    PendingIntent.getService(
                        this,
                        42,
                        Intent(this, ProximityService::class.java).setAction(ACTION_DISMISS),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                ).build()
            )
            .build()
        getSystemService(NotificationManager::class.java).notify(ALERT_NOTIFICATION_ID, notification)
        vibrate()
        // Stop location updates without releasing the player: the alert must finish
        // even after the proximity tracking has stopped.
        if (::locationManager.isInitialized) locationManager.removeUpdates(this)
        trackingProviders = emptySet()
        broadcastTrackingState(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        playArrivalSound()
        if (alertPlayer == null) stopSelf()
    }

    private fun dismissArrivalAlert() {
        alertPlayer?.stop()
        alertPlayer?.release()
        alertPlayer = null
        val vibrator = if (Build.VERSION.SDK_INT >= 31) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(VIBRATOR_SERVICE) as Vibrator
        }
        vibrator.cancel()
        getSystemService(NotificationManager::class.java).cancel(ALERT_NOTIFICATION_ID)
        stopSelf()
    }

    private fun playArrivalSound() {
        val audioManager = getSystemService(AudioManager::class.java)
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val preferredDevice = if (headphonesOnly) {
            outputs.firstOrNull { device ->
                device.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    device.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    device.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    (Build.VERSION.SDK_INT >= 31 && device.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        } else {
            outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        }
        if (preferredDevice == null) return
        try {
            alertPlayer?.release()
            alertPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(this@ProximityService, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM))
                setPreferredDevice(preferredDevice)
                setVolume(0.72f, 0.72f)
                setOnCompletionListener { player ->
                    player.release()
                    if (alertPlayer === player) alertPlayer = null
                    stopSelf()
                }
                prepare()
                start()
            }
        } catch (_: Exception) {
            alertPlayer?.release()
            alertPlayer = null
            stopSelf()
        }
    }

    private fun buildTrackingNotification(message: String = "Alerte à ${formatDistance(radiusMeters)} de la destination"): Notification =
        Notification.Builder(this, TRACKING_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("ProxiWake est actif")
            .setContentText(message)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(appPendingIntent())
            .build()

    private fun updateTrackingNotification(message: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildTrackingNotification(message))
    }

    private fun appPendingIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun vibrate() {
        val vibrator = if (Build.VERSION.SDK_INT >= 31) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(VIBRATOR_SERVICE) as Vibrator
        }
        if (Build.VERSION.SDK_INT >= 26) {
            vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 700, 400, 700, 400, 1_200), -1))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(longArrayOf(0, 700, 400, 700, 400, 1_200), -1)
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = getSystemService(NotificationManager::class.java)
        val trackingChannel = NotificationChannel(
            TRACKING_CHANNEL_ID,
            "Suivi de destination",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Indique que ProxiWake surveille votre distance à la destination."
        }
        val alertChannel = NotificationChannel(
            ALERT_CHANNEL_ID,
            "Alerte de proximité",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Alerte sonore lorsque vous approchez de votre destination"
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 700, 400, 700, 400, 1_200)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(trackingChannel)
        manager.createNotificationChannel(alertChannel)
    }

    private fun stopTracking() {
        if (::locationManager.isInitialized) locationManager.removeUpdates(this)
        alertPlayer?.release()
        alertPlayer = null
        trackingProviders = emptySet()
        broadcastTrackingState(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun broadcastTrackingState(isTracking: Boolean) {
        getSharedPreferences("proxi_wake", MODE_PRIVATE).edit()
            .putBoolean("tracking", isTracking)
            .apply()
        sendBroadcast(
            Intent(ACTION_TRACKING_STATE)
                .setPackage(packageName)
                .putExtra(EXTRA_TRACKING, isTracking)
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun formatDistance(meters: Int): String =
        if (meters >= 1_000) "%.1f km".format(meters / 1_000.0) else "$meters m"

    companion object {
        const val ACTION_START = "fr.proxi.wake.action.START"
        const val ACTION_STOP = "fr.proxi.wake.action.STOP"
        const val ACTION_DISMISS = "fr.proxi.wake.action.DISMISS"
        const val ACTION_TRACKING_STATE = "fr.proxi.wake.action.TRACKING_STATE"
        const val EXTRA_LATITUDE = "latitude"
        const val EXTRA_LONGITUDE = "longitude"
        const val EXTRA_RADIUS = "radius_meters"
        const val EXTRA_HEADPHONES_ONLY = "headphones_only"
        const val EXTRA_TRACKING = "tracking"
        private const val TRACKING_CHANNEL_ID = "tracking"
        private const val ALERT_CHANNEL_ID = "arrival_alert_v2"
        private const val NOTIFICATION_ID = 1
        private const val ALERT_NOTIFICATION_ID = 2
        private const val LOCATION_INTERVAL_MS = 5_000L
        private const val MIN_DISTANCE_METERS = 10f
        private const val MAX_CACHED_LOCATION_AGE_MS = 2 * 60 * 1_000L
    }
}
