package com.battagram.nativegps;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;

import com.google.appinventor.components.annotations.Extension;
import com.google.appinventor.components.annotations.SimpleEvent;
import com.google.appinventor.components.annotations.SimpleFunction;
import com.google.appinventor.components.annotations.SimpleProperty;
import com.google.appinventor.components.runtime.AndroidNonvisibleComponent;
import com.google.appinventor.components.runtime.ComponentContainer;
import com.google.appinventor.components.runtime.EventDispatcher;
import com.google.appinventor.components.runtime.errors.PermissionException;
import com.google.appinventor.components.runtime.PermissionResultHandler;

import org.json.JSONObject;

/**
 * Native foreground GPS publisher for Battagram Ride.
 * The JavaScript bridge supplies the same Firebase anonymous-auth identity used by the app.
 */
@Extension(description = "Native foreground GPS service for Battagram Ride. Uploads the driver's live location directly to Firebase while online.")
public class NativeRideGps extends AndroidNonvisibleComponent {
    private static final String PREFS = "BattagramNativeGps";
    private static final String ACTION_EVENT = "com.battagram.nativegps.STATUS";
    private final Context context;
    private final android.content.SharedPreferences prefs;

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !ACTION_EVENT.equals(intent.getAction())) return;
            final String status = intent.getStringExtra("status");
            final String message = intent.getStringExtra("message");
            form.runOnUiThread(() -> StatusChanged(status == null ? "" : status,
                    message == null ? "" : message));
        }
    };

    public NativeRideGps(ComponentContainer container) {
        super(container.$form());
        context = form.getApplicationContext();
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        IntentFilter filter = new IntentFilter(ACTION_EVENT);
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            context.registerReceiver(statusReceiver, filter);
        }
    }

    /** Stores the Firebase URL, API key, current UID and anonymous-auth refresh credentials. */
    @SimpleFunction(description = "Stores the Firebase configuration and the existing driver's anonymous-auth UID and tokens. Call this before Start.")
    public void Configure(String configJson) {
        try {
            JSONObject config = new JSONObject(configJson);
            String[] required = {"apiKey", "databaseURL", "uid", "idToken", "refreshToken", "name", "phone", "vehicleCategory"};
            for (String key : required) {
                if (config.optString(key, "").trim().isEmpty()) {
                    throw new IllegalArgumentException("Missing configuration field: " + key);
                }
            }
            String category = config.optString("vehicleCategory", "");
            if (!isSupportedVehicleCategory(category)) {
                throw new IllegalArgumentException("Unsupported vehicle category: " + category);
            }
            String databaseUrl = config.optString("databaseURL", "").replaceAll("/+$", "");
            config.put("databaseURL", databaseUrl);
            if (config.optLong("expiry", 0L) <= 0L) {
                config.put("expiry", System.currentTimeMillis() + 3600000L);
            }
            prefs.edit().putString("config", config.toString()).apply();
            prefs.edit().putString("lastStatus", "CONFIGURED").putString("lastMessage", "Firebase identity configured").apply();
            StatusChanged("CONFIGURED", "Firebase identity configured");
        } catch (Exception e) {
            setStatus("CONFIG_ERROR", e.getMessage());
        }
    }

    /** Starts the foreground location service. Fine or coarse location must already be granted. */
    @SimpleFunction(description = "Starts the native foreground GPS service. Ask for location permission before calling this method.")
    public void Start() {
        if (Build.VERSION.SDK_INT >= 33
                && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            form.askPermission(Manifest.permission.POST_NOTIFICATIONS, new PermissionResultHandler() {
                @Override public void HandlePermissionResponse(String permission, boolean granted) {
                    if (!granted) {
                        setStatus("NOTIFICATION_PERMISSION_REQUIRED",
                                "Allow Battagram Ride notifications so passenger location alerts can appear while the app is closed");
                    }
                }
            });
        }
        if (context.checkCallingOrSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                && context.checkCallingOrSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            throw new PermissionException(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        String config = prefs.getString("config", "");
        if (config.isEmpty()) {
            setStatus("CONFIG_ERROR", "Call Configure before Start");
            return;
        }
        Intent intent = new Intent(context, RideLocationService.class);
        intent.setAction(RideLocationService.ACTION_START);
        intent.putExtra("forceImmediateUpload", true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
        setStatus("STARTING", "Foreground GPS service is starting");
    }

    /** Stops the foreground service and requests deletion of this UID's live-location node. */
    @SimpleFunction(description = "Stops GPS updates, removes the persistent notification and asks Firebase to delete this driver's live location.")
    public void Stop() {
        prefs.edit().putBoolean("online", false).apply();
        Intent intent = new Intent(context, RideLocationService.class);
        intent.setAction(RideLocationService.ACTION_STOP);
        try {
            // Stop is invoked from the visible app when the driver taps OFFLINE.
            context.startService(intent);
        } catch (Exception e) {
            context.stopService(new Intent(context, RideLocationService.class));
            setStatus("STOP_REQUESTED", e.getMessage());
        }
    }

    /** Returns whether the service is expected to be running in online mode. */
    @SimpleFunction(description = "Returns true while the native location service is marked online.")
    public boolean IsOnline() {
        return prefs.getBoolean("online", false);
    }

    /** Returns the latest status saved by the service. */
    @SimpleProperty(description = "Latest native GPS service status.")
    public String LastStatus() {
        return prefs.getString("lastStatus", "IDLE");
    }

    /** Returns the latest explanatory status message. */
    @SimpleProperty(description = "Latest native GPS service status message.")
    public String LastMessage() {
        return prefs.getString("lastMessage", "");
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

    private void setStatus(String status, String message) {
        prefs.edit().putString("lastStatus", status).putString("lastMessage", message == null ? "" : message).apply();
        StatusChanged(status, message == null ? "" : message);
    }

    @SimpleEvent(description = "Reports the native GPS service status and any explanatory message.")
    public void StatusChanged(String status, String message) {
        EventDispatcher.dispatchEvent(this, "StatusChanged", status, message);
    }

}
