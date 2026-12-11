# Battagram Native GPS Extension

This Rush 2 project builds a real MIT App Inventor `.aix` extension. The extension starts an Android foreground location service and uploads to the existing Battagram Ride Firebase Realtime Database path `liveLocations/{uid}`.

## Runtime bridge contract

1. Call `Configure(configJson)` with JSON fields: `apiKey`, `databaseURL`, `uid`, `idToken`, `refreshToken`, `expiry` (milliseconds since epoch), `name`, `phone`, and `vehicleCategory` (`Bike`, `Car`, `Taxi`, `Rickshaw`, `Dyna`, `Suzuki`, `Jeep`, `Van`, `Coaster`, `Truck`, `Other`, or `Auto`).
2. After Android location permission has been granted, call `Start()`.
3. Call `Stop()` to stop sampling and remove `liveLocations/{uid}`.

The service refreshes the existing anonymous Firebase ID token using the refresh token and verifies that the refreshed UID remains identical before writing. It never uses Firebase Admin credentials or a service-account key.

## Location policy

- GPS/network provider samples are checked for accuracy <= 100 meters.
- Movement is inferred from GPS displacement (at least 30 meters within 3 minutes).
- Moving upload interval: 2 minutes; stationary upload interval: 5 minutes.
- Failed uploads keep the latest fix for retry when connectivity returns.
- Firebase fields match the existing web passenger search: `latitude`, `longitude`, `accuracy`, `locationCapturedAt`, `geohash`, `online`, `lastUpdated`, `vehicleCategory`.

## Build

GitHub Actions builds this project with Rush 2. The `.aix` file is attached to the workflow run as an artifact named `BattagramNativeGps-AIX`.

A successful build does not replace real-device testing. Verify foreground notification, background operation, Firebase writes, network retry, and the Offline button on the target Infinix Android device.
