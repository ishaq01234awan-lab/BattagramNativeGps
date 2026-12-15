package com.battagram.nativegps;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Android foreground service: GPS -> Firebase Realtime Database, without WebView polling. */
public class RideLocationService extends Service implements LocationListener {
    public static final String ACTION_START = "com.battagram.nativegps.START";
    public static final String ACTION_STOP = "com.battagram.nativegps.STOP";
    private static final String PREFS = "BattagramNativeGps";
    private static final String CHANNEL_ID = "battagram_ride_live_location";
    private static final String SHARE_CHANNEL_ID = "battagram_passenger_location_requests";
    private static final int NOTIFICATION_ID = 331529;
    private static final long SAMPLE_MIN_TIME_MS = 15000L;
    private static final long MOVING_UPLOAD_MS = 120000L;
    private static final long STILL_UPLOAD_MS = 300000L;
    private static final long RETRY_MS = 30000L;
    private static final float MAX_ACCURACY_METERS = 250.0f;

    private android.content.SharedPreferences prefs;
    private LocationManager locationManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private final ExecutorService shareNetwork = Executors.newSingleThreadExecutor();
    private final AtomicBoolean pollingShareRequests = new AtomicBoolean(false);
    private final AtomicBoolean uploading = new AtomicBoolean(false);
    private Location previousLocation;
    private long movingUntil = 0L;
    private long lastUploadAt = 0L;
    private JSONObject latestPayload;
    private boolean gpsRequested = false;
    private boolean networkRequested = false;

    private final Runnable sharePollRunnable = new Runnable() {
        @Override public void run() {
            if (!prefs.getBoolean("online", false)) return;
            try {
                shareNetwork.execute(() -> pollPassengerLocationRequests());
            } catch (Exception e) {
                report("SHARE_POLL_ERROR", e.getMessage());
            }
            mainHandler.postDelayed(this, 15000L);
        }
    };

    private final Runnable retryRunnable = new Runnable() {
        @Override public void run() {
            if (!prefs.getBoolean("online", false)) return;
            startLocationUpdates();
            maybeUploadLatest();
            mainHandler.postDelayed(this, RETRY_MS);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            prefs.edit().putBoolean("online", false).apply();
            stopLocationUpdates();
            mainHandler.removeCallbacks(retryRunnable);
            mainHandler.removeCallbacks(sharePollRunnable);
            stopForegroundCompat();
            deleteLiveLocationThenStop(startId);
            return START_NOT_STICKY;
        }

        String savedConfig = prefs.getString("config", "");
        if (savedConfig.isEmpty()) {
            report("CONFIG_ERROR", "Firebase configuration is missing");
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        // A fresh GO ONLINE session must upload its first GPS fix immediately.
        // Do not let a previous session's 2/5-minute throttle delay the new session.
        boolean wasOnline = prefs.getBoolean("online", false);
        boolean forceImmediateUpload = intent != null && intent.getBooleanExtra("forceImmediateUpload", false);
        if (!wasOnline || forceImmediateUpload) {
            // Every explicit tap on GO ONLINE starts with an immediate first upload.
            // START_STICKY restarts (null intent) retain the normal 2/5-minute throttle.
            lastUploadAt = 0L;
            latestPayload = null;
            previousLocation = null;
            movingUntil = 0L;
            prefs.edit()
                    .putLong("lastUploadAt", 0L)
                    .remove("pendingPayload")
                    .remove("pendingCapturedAt")
                    .apply();
        }
        prefs.edit().putBoolean("online", true).apply();
        try {
            startForegroundCompat();
        } catch (Exception e) {
            report("FOREGROUND_ERROR", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            prefs.edit().putBoolean("online", false).apply();
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        startLocationUpdates();
        mainHandler.removeCallbacks(retryRunnable);
        mainHandler.postDelayed(retryRunnable, RETRY_MS);
        mainHandler.removeCallbacks(sharePollRunnable);
        mainHandler.post(sharePollRunnable);
        report("SERVICE_RUNNING", "Battagram Ride location service is active");
        return START_STICKY;
    }

    /**
     * Checks the authenticated driver's own request queue while the foreground
     * location service is alive. This works with the app process in the background
     * or closed; it does not depend on WebView timers or an FCM token.
     */
    private void pollPassengerLocationRequests() {
        if (!prefs.getBoolean("online", false) || !pollingShareRequests.compareAndSet(false, true)) return;
        HttpURLConnection connection = null;
        try {
            JSONObject config = new JSONObject(prefs.getString("config", "{}"));
            config = refreshTokenIfNeeded(config);
            String uid = config.optString("uid", "");
            String token = config.optString("idToken", "");
            String base = config.optString("databaseURL", "").replaceAll("/+$", "");
            if (uid.isEmpty() || token.isEmpty() || base.isEmpty() || !isNetworkAvailable()) return;
            URL url = new URL(base + "/locationShareRequests/" + Uri.encode(uid) + ".json?auth=" + URLEncoder.encode(token, "UTF-8"));
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(10000);
            int code = connection.getResponseCode();
            String response = readResponse(connection, code);
            connection.disconnect();
            connection = null;
            if (code == 404 || "null".equals(response.trim())) return;
            if (code < 200 || code >= 300) throw new Exception("Location-share request read HTTP " + code + ": " + response);
            JSONObject requests = new JSONObject(response);
            java.util.Iterator<String> keys = requests.keys();
            while (keys.hasNext() && prefs.getBoolean("online", false)) {
                String passengerUid = keys.next();
                JSONObject request = requests.optJSONObject(passengerUid);
                if (request == null || !"pending".equalsIgnoreCase(request.optString("status", ""))) continue;
                long expiresAt = request.optLong("expiresAt", 0L);
                if (expiresAt > 0L && expiresAt < System.currentTimeMillis()) continue;
                double lat = request.optDouble("latitude", Double.NaN);
                double lng = request.optDouble("longitude", Double.NaN);
                if (Double.isNaN(lat) || Double.isInfinite(lat) || Double.isNaN(lng) || Double.isInfinite(lng) || lat < -90 || lat > 90 || lng < -180 || lng > 180) continue;
                NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (manager == null || (Build.VERSION.SDK_INT >= 24 && !manager.areNotificationsEnabled())) {
                    report("NOTIFICATION_PERMISSION_REQUIRED", "Enable Battagram Ride notifications to receive passenger location requests");
                    return;
                }
                showPassengerLocationNotification(manager, passengerUid, request, lat, lng);
                JSONObject patch = new JSONObject();
                patch.put("status", "received");
                patch.put("driverReceivedAt", new JSONObject().put(".sv", "timestamp"));
                URL updateUrl = new URL(base + "/locationShareRequests/" + Uri.encode(uid) + "/" + Uri.encode(passengerUid) + ".json?auth=" + URLEncoder.encode(token, "UTF-8"));
                HttpURLConnection update = (HttpURLConnection) updateUrl.openConnection();
                update.setRequestMethod("PATCH");
                update.setConnectTimeout(10000);
                update.setReadTimeout(10000);
                update.setDoOutput(true);
                update.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                try (OutputStream output = update.getOutputStream()) {
                    output.write(patch.toString().getBytes(StandardCharsets.UTF_8));
                }
                int updateCode = update.getResponseCode();
                String updateResponse = readResponse(update, updateCode);
                update.disconnect();
                if (updateCode < 200 || updateCode >= 300) throw new Exception("Location-share acknowledgement HTTP " + updateCode + ": " + updateResponse);
                report("PASSENGER_LOCATION_RECEIVED", "A passenger shared their location. Tap the notification to open the map.");
            }
        } catch (Exception e) {
            report("SHARE_POLL_ERROR", e.getMessage());
        } finally {
            if (connection != null) connection.disconnect();
            pollingShareRequests.set(false);
        }
    }

    private void showPassengerLocationNotification(NotificationManager manager, String passengerUid,
            JSONObject request, double latitude, double longitude) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(SHARE_CHANNEL_ID,
                    "Passenger location requests", NotificationManager.IMPORTANCE_HIGH);
            channel.setDescription("Alerts drivers when a passenger shares their current location");
            channel.enableVibration(true);
            manager.createNotificationChannel(channel);
        }
        String passengerName = request.optString("passengerName", "Passenger");
        String passengerPhone = request.optString("passengerPhone", "");
        String text = passengerPhone.isEmpty()
                ? passengerName + " shared a location. Tap to view."
                : passengerName + " (" + passengerPhone + ") shared a location. Tap to view.";
        Uri mapUri = Uri.parse(String.format(Locale.US,
                "https://www.google.com/maps/search/?api=1&query=%.7f,%.7f", latitude, longitude));
        Intent mapIntent = new Intent(Intent.ACTION_VIEW, mapUri);
        mapIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        int requestCode = 450000 + (passengerUid.hashCode() & 0x000FFFFF);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent contentIntent = PendingIntent.getActivity(this, requestCode, mapIntent, flags);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, SHARE_CHANNEL_ID)
                : new Notification.Builder(this);
        Notification notification = builder
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("Battagram Ride: Passenger location")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setPriority(Notification.PRIORITY_HIGH)
                .build();
        manager.notify(requestCode, notification);
    }

    private void startForegroundCompat() {
        createNotificationChannel();
        Notification notification = buildNotification("Sharing your live location");
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "Battagram Ride live location", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Visible while a driver is online and sharing location");
            channel.setShowBadge(false);
            NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager != null) manager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification(String text) {
        Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
        PendingIntent pending = null;
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            pending = PendingIntent.getActivity(this, NOTIFICATION_ID, launch, flags);
        }
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        builder.setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("Battagram Ride")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setPriority(Notification.PRIORITY_LOW);
        if (pending != null) builder.setContentIntent(pending);
        return builder.build();
    }

    private boolean hasLocationPermission() {
        return checkCallingOrSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkCallingOrSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void startLocationUpdates() {
        if (!hasLocationPermission()) {
            report("PERMISSION_REQUIRED", "Allow location permission, then go online again");
            prefs.edit().putBoolean("online", false).apply();
            stopSelf();
            return;
        }
        if (locationManager == null) {
            report("GPS_ERROR", "Location manager is unavailable");
            return;
        }
        try {
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) && !gpsRequested) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, SAMPLE_MIN_TIME_MS, 0f, this, Looper.getMainLooper());
                gpsRequested = true;
                Location lastGps = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                if (lastGps != null) onLocationChanged(lastGps);
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) && !networkRequested) {
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, SAMPLE_MIN_TIME_MS, 0f, this, Looper.getMainLooper());
                networkRequested = true;
            }
            if (!gpsRequested) report("GPS_OFF", "Turn on phone Location/GPS to share your live position");
        } catch (SecurityException e) {
            report("PERMISSION_REQUIRED", e.getMessage());
        } catch (Exception e) {
            report("GPS_ERROR", e.getMessage());
        }
    }

    private void stopLocationUpdates() {
        if (locationManager != null && (gpsRequested || networkRequested)) {
            try { locationManager.removeUpdates(this); } catch (Exception ignored) { }
        }
        gpsRequested = false;
        networkRequested = false;
    }

    @Override public void onLocationChanged(Location location) {
        if (location == null || !prefs.getBoolean("online", false)) return;
        float accuracy = location.hasAccuracy() ? location.getAccuracy() : 9999f;
        if (accuracy <= 0f || accuracy > MAX_ACCURACY_METERS) {
            report("GPS_WEAK", "Waiting for GPS accuracy within 250 meters");
            return;
        }
        long now = System.currentTimeMillis();
        if (previousLocation != null) {
            long elapsed = now - previousLocation.getTime();
            float distance = location.distanceTo(previousLocation);
            if (elapsed > 0 && elapsed <= 180000L && distance >= 30f) {
                movingUntil = now + 150000L;
            }
        }
        previousLocation = new Location(location);
        JSONObject payload = createLocationPayload(location, now);
        if (payload == null) return;
        latestPayload = payload;
        prefs.edit().putString("pendingPayload", payload.toString()).putLong("pendingCapturedAt", now).apply();
        report("GPS_READY", String.format(Locale.US, "GPS fix %.0f m; waiting to upload", accuracy));
        maybeUploadLatest();
    }

    private JSONObject createLocationPayload(Location location, long capturedAt) {
        try {
            JSONObject payload = new JSONObject();
            JSONObject config = new JSONObject(prefs.getString("config", "{}"));
            String category = config.optString("vehicleCategory", "");
            if (!isSupportedVehicleCategory(category)) {
                report("CONFIG_ERROR", "Unsupported vehicle category: " + category);
                return null;
            }
            payload.put("latitude", location.getLatitude());
            payload.put("longitude", location.getLongitude());
            payload.put("accuracy", (double) location.getAccuracy());
            payload.put("locationCapturedAt", capturedAt);
            payload.put("geohash", geohashForLocation(location.getLatitude(), location.getLongitude(), 9));
            payload.put("online", true);
            payload.put("lastUpdated", new JSONObject().put(".sv", "timestamp"));
            payload.put("vehicleCategory", category);
            return payload;
        } catch (Exception e) {
            report("PAYLOAD_ERROR", e.getMessage());
            return null;
        }
    }

    private long requiredInterval() {
        return System.currentTimeMillis() < movingUntil ? MOVING_UPLOAD_MS : STILL_UPLOAD_MS;
    }

    private void maybeUploadLatest() {
        if (!prefs.getBoolean("online", false) || uploading.get()) return;
        if (latestPayload == null) {
            try {
                String saved = prefs.getString("pendingPayload", "");
                if (!saved.isEmpty()) latestPayload = new JSONObject(saved);
            } catch (Exception ignored) { }
        }
        if (latestPayload == null) return;
        long now = System.currentTimeMillis();
        long capturedAt = prefs.getLong("pendingCapturedAt", 0L);
        if (capturedAt <= 0L || now - capturedAt > 240000L) {
            report("GPS_STALE", "Waiting for a fresh GPS location");
            return;
        }
        if (lastUploadAt <= 0L) lastUploadAt = prefs.getLong("lastUploadAt", 0L);
        if (lastUploadAt > 0L && now - lastUploadAt < requiredInterval()) {
            long waitSeconds = Math.max(1L, (requiredInterval() - (now - lastUploadAt)) / 1000L);
            report("UPLOAD_DEFERRED", "Next scheduled upload in " + waitSeconds + " seconds");
            return;
        }
        final JSONObject body;
        try { body = new JSONObject(latestPayload.toString()); }
        catch (Exception e) { return; }
        if (!uploading.compareAndSet(false, true)) {
            report("UPLOAD_QUEUED", "A location upload is already in progress");
            return;
        }
        report("UPLOAD_STARTED", "Sending the latest GPS location to Firebase");
        try {
            network.execute(() -> uploadLocation(body));
        } catch (Exception e) {
            uploading.set(false);
            report("UPLOAD_RETRY", "Could not start upload: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    private void uploadLocation(JSONObject payload) {
        try {
            if (!prefs.getBoolean("online", false)) return;
            JSONObject config = new JSONObject(prefs.getString("config", "{}"));
            if (!isNetworkAvailable()) {
                report("NETWORK_WAIT", "No internet connection; latest GPS fix is saved for retry");
                return;
            }
            config = refreshTokenIfNeeded(config);
            String uid = config.optString("uid", "");
            String token = config.optString("idToken", "");
            String base = config.optString("databaseURL", "").replaceAll("/+$", "");
            if (uid.isEmpty() || token.isEmpty() || base.isEmpty()) throw new Exception("Firebase credentials are incomplete");
            URL url = new URL(base + "/liveLocations/" + Uri.encode(uid) + ".json?auth=" + URLEncoder.encode(token, "UTF-8"));
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("PUT");
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(15000);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream output = connection.getOutputStream()) { output.write(bytes); }
            int code = connection.getResponseCode();
            String response = readResponse(connection, code);
            connection.disconnect();
            if (code < 200 || code >= 300) throw new Exception("Firebase HTTP " + code + ": " + response);

            lastUploadAt = System.currentTimeMillis();
            long sentCapturedAt = payload.optLong("locationCapturedAt", 0L);
            long currentPendingAt = prefs.getLong("pendingCapturedAt", 0L);
            prefs.edit().putLong("lastUploadAt", lastUploadAt).apply();
            if (currentPendingAt == sentCapturedAt) {
                prefs.edit().remove("pendingPayload").remove("pendingCapturedAt").apply();
                latestPayload = null;
            }
            report("ONLINE", "Live location uploaded to Firebase");
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            report(msg.contains("HTTP 401") || msg.contains("HTTP 403") ? "AUTH_OR_RULES_ERROR" : "UPLOAD_RETRY", msg);
        } finally {
            uploading.set(false);
            // The 30-second retry loop handles queued fixes and network recovery without a tight retry loop.
        }
    }

    private JSONObject refreshTokenIfNeeded(JSONObject config) throws Exception {
        long expiry = config.optLong("expiry", 0L);
        if (expiry > System.currentTimeMillis() + 120000L) return config;
        String apiKey = config.optString("apiKey", "");
        String refreshToken = config.optString("refreshToken", "");
        if (apiKey.isEmpty() || refreshToken.isEmpty()) throw new Exception("Firebase refresh token is missing");
        URL url = new URL("https://securetoken.googleapis.com/v1/token?key=" + URLEncoder.encode(apiKey, "UTF-8"));
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(15000);
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8");
        String form = "grant_type=refresh_token&refresh_token=" + URLEncoder.encode(refreshToken, "UTF-8");
        try (OutputStream output = connection.getOutputStream()) { output.write(form.getBytes(StandardCharsets.UTF_8)); }
        int code = connection.getResponseCode();
        String response = readResponse(connection, code);
        connection.disconnect();
        JSONObject result = new JSONObject(response);
        if (code < 200 || code >= 300) throw new Exception("Firebase token refresh HTTP " + code + ": " + result.optString("error", response));
        String newUid = result.optString("user_id", config.optString("uid", ""));
        if (!newUid.equals(config.optString("uid", ""))) {
            throw new Exception("Firebase UID changed during token refresh; refusing to upload to another account");
        }
        config.put("idToken", result.getString("id_token"));
        config.put("refreshToken", result.optString("refresh_token", refreshToken));
        config.put("expiry", System.currentTimeMillis() + result.optLong("expires_in", 3600L) * 1000L);
        prefs.edit().putString("config", config.toString()).apply();
        return config;
    }

    private String readResponse(HttpURLConnection connection, int code) throws Exception {
        InputStream input = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
        if (input == null) return "";
        StringBuilder result = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) result.append(line);
        }
        return result.toString();
    }

    private boolean isNetworkAvailable() {
        try {
            ConnectivityManager manager = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (manager == null) return false;
            if (Build.VERSION.SDK_INT >= 23) {
                android.net.Network network = manager.getActiveNetwork();
                if (network == null) return false;
                android.net.NetworkCapabilities caps = manager.getNetworkCapabilities(network);
                if (caps == null || !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false;
                return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            }
            NetworkInfo info = manager.getActiveNetworkInfo();
            return info != null && info.isConnected();
        } catch (Exception ignored) {
            return false;
        }
    }

    private void deleteLiveLocationThenStop(int startId) {
        network.execute(() -> {
            try {
                JSONObject config = new JSONObject(prefs.getString("config", "{}"));
                config = refreshTokenIfNeeded(config);
                String uid = config.optString("uid", "");
                String token = config.optString("idToken", "");
                String base = config.optString("databaseURL", "").replaceAll("/+$", "");
                if (!uid.isEmpty() && !token.isEmpty() && !base.isEmpty() && isNetworkAvailable()) {
                    URL url = new URL(base + "/liveLocations/" + Uri.encode(uid) + ".json?auth=" + URLEncoder.encode(token, "UTF-8"));
                    HttpURLConnection connection = (HttpURLConnection) url.openConnection();
                    connection.setRequestMethod("DELETE");
                    connection.setConnectTimeout(10000);
                    connection.setReadTimeout(10000);
                    int code = connection.getResponseCode();
                    readResponse(connection, code);
                    connection.disconnect();
                    if (code < 200 || code >= 300) throw new Exception("Firebase delete HTTP " + code);
                    report("OFFLINE", "Driver location removed from Firebase");
                } else {
                    report("OFFLINE_PENDING", "Service stopped; Firebase cleanup will rely on the app or the 8-minute stale-location rule");
                }
            } catch (Exception e) {
                report("OFFLINE_PENDING", e.getMessage());
            } finally {
                stopSelf(startId);
            }
        });
    }

    private void report(String status, String message) {
        String safeMessage = message == null ? "" : message;
        prefs.edit().putString("lastStatus", status).putString("lastMessage", safeMessage).apply();
        Intent event = new Intent("com.battagram.nativegps.STATUS");
        event.setPackage(getPackageName());
        event.putExtra("status", status);
        event.putExtra("message", safeMessage);
        sendBroadcast(event);
    }

    private void stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
    }

    private static boolean isSupportedVehicleCategory(String value) {
        if (value == null) return false;
        switch (value.trim()) {
            case "Bike":
            case "Car":
            case "Taxi":
            case "Rickshaw":
            case "Dyna":
            case "Suzuki":
            case "Jeep":
            case "Van":
            case "Coaster":
            case "Truck":
            case "Other":
            case "Auto":
                return true;
            default:
                return false;
        }
    }

    private static String geohashForLocation(double latitude, double longitude, int precision) {
        final String alphabet = "0123456789bcdefghjkmnpqrstuvwxyz";
        double[] latRange = {-90.0, 90.0};
        double[] lngRange = {-180.0, 180.0};
        boolean even = true;
        int bit = 0;
        int ch = 0;
        StringBuilder hash = new StringBuilder();
        while (hash.length() < precision) {
            if (even) {
                double mid = (lngRange[0] + lngRange[1]) / 2.0;
                if (longitude >= mid) { ch = (ch << 1) | 1; lngRange[0] = mid; }
                else { ch <<= 1; lngRange[1] = mid; }
            } else {
                double mid = (latRange[0] + latRange[1]) / 2.0;
                if (latitude >= mid) { ch = (ch << 1) | 1; latRange[0] = mid; }
                else { ch <<= 1; latRange[1] = mid; }
            }
            even = !even;
            bit++;
            if (bit == 5) {
                hash.append(alphabet.charAt(ch));
                bit = 0;
                ch = 0;
            }
        }
        return hash.toString();
    }

    @Override public void onProviderEnabled(String provider) {
        report("GPS_READY", provider + " provider enabled");
        startLocationUpdates();
    }

    @Override public void onProviderDisabled(String provider) {
        report("GPS_OFF", provider + " provider disabled");
    }

    @Override public void onStatusChanged(String provider, int status, Bundle extras) { }

    @Override public void onDestroy() {
        mainHandler.removeCallbacks(retryRunnable);
        mainHandler.removeCallbacks(sharePollRunnable);
        stopLocationUpdates();
        if (prefs != null && prefs.getBoolean("online", false)) {
            // START_STICKY can restart the service after Android reclaims its process.
            report("SERVICE_RESTARTING", "Android stopped the process; restart requested");
        }
        network.shutdown();
        shareNetwork.shutdown();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
