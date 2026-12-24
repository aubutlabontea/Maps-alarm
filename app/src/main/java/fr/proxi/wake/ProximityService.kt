package fr.proxi.wake

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.content.Context

class ProximityService : Service(), LocationListener {
    private lateinit var locationManager: LocationManager
    private var destinationLatitude = 0.0
    private var destinationLongitude = 0.0
    private var radiusMeters = 2_000

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        createNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopTracking()
            ACTION_START -> {
                destinationLatitude = intent.getDoubleExtra(EXTRA_LATITUDE, Double.NaN)
                destinationLongitude = intent.getDoubleExtra(EXTRA_LONGITUDE, Double.NaN)
                radiusMeters = intent.getIntExtra(EXTRA_RADIUS, 2_000)
                if (destinationLatitude.isNaN() || destinationLongitude.isNaN()) {
                    stopTracking()
                    return START_NOT_STICKY
                }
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
        broadcastTrackingState(true)
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            stopTracking()
            return
        }
        try {
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                LOCATION_INTERVAL_MS,
                MIN_DISTANCE_METERS,
                this,
                Looper.getMainLooper()
            )
            if (locationManager.getProvider(LocationManager.NETWORK_PROVIDER) != null) {
                locationManager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    LOCATION_INTERVAL_MS,
                    MIN_DISTANCE_METERS,
                    this,
                    Looper.getMainLooper()
                )
            }
        } catch (exception: SecurityException) {
            stopTracking()
        } catch (exception: IllegalArgumentException) {
            stopTracking()
        }
    }

    override fun onLocationChanged(location: Location) {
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
            triggerArrivalAlert()
            return
        }
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(NOTIFICATION_ID, buildTrackingNotification(remainingMeters))
    }

    @Deprecated("Deprecated in Android API")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    override fun onProviderEnabled(provider: String) = Unit

    override fun onProviderDisabled(provider: String) = Unit

    private fun triggerArrivalAlert() {
        val notification = Notification.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("Vous approchez de votre destination")
            .setContentText("Vous êtes dans le rayon de ${formatDistance(radiusMeters)}.")
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(appPendingIntent())
            .build()
        getSystemService(NotificationManager::class.java).notify(ALERT_NOTIFICATION_ID, notification)
        vibrate()
        stopTracking()
    }

    private fun buildTrackingNotification(remainingMeters: Float? = null): Notification {
        val text = if (remainingMeters == null) {
            "Alerte à ${formatDistance(radiusMeters)} de la destination"
        } else {
            "Distance restante : ${formatDistance(remainingMeters.toInt())}"
        }
        return Notification.Builder(this, TRACKING_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("ProxiWake est actif")
            .setContentText(text)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setContentIntent(appPendingIntent())
            .build()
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
            vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 700, 400, 700, 400, 1200), -1))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(longArrayOf(0, 700, 400, 700, 400, 1200), -1)
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = getSystemService(NotificationManager::class.java)
        val trackingChannel = NotificationChannel(
            TRACKING_CHANNEL_ID,
            "Suivi de destination",
            NotificationManager.IMPORTANCE_LOW
        )
        val alertChannel = NotificationChannel(
            ALERT_CHANNEL_ID,
            "Alerte de proximité",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Alerte sonore lorsque vous approchez de votre destination"
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 700, 400, 700, 400, 1200)
            setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM), Notification.AUDIO_ATTRIBUTES_DEFAULT)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(trackingChannel)
        manager.createNotificationChannel(alertChannel)
    }

    private fun stopTracking() {
        if (::locationManager.isInitialized) locationManager.removeUpdates(this)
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
        const val ACTION_TRACKING_STATE = "fr.proxi.wake.action.TRACKING_STATE"
        const val EXTRA_LATITUDE = "latitude"
        const val EXTRA_LONGITUDE = "longitude"
        const val EXTRA_RADIUS = "radius_meters"
        const val EXTRA_TRACKING = "tracking"
        private const val TRACKING_CHANNEL_ID = "tracking"
        private const val ALERT_CHANNEL_ID = "arrival_alert"
        private const val NOTIFICATION_ID = 1
        private const val ALERT_NOTIFICATION_ID = 2
        private const val LOCATION_INTERVAL_MS = 5_000L
        private const val MIN_DISTANCE_METERS = 10f
    }
}
