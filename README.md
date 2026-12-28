# Turner's Post (v1.0.2)
Custom hands-free British motorcycle cockpit messaging app for Brian J. Turner.

- **Phone APK (`TurnersPost-Phone.apk`):** Google Pixel 10 Pro (Android 10–17, arm64-v8a). Built-in offline Kokoro **Emma (`bf_emma`)** British voice, offline Streaming Zipformer speech-to-text, Ontario senior scam shield, offline cellular SMS replies with automatic call-me sign-off, and self-healing Fire Stick auto-handshake.
- **TV APK (`TurnersPost-TV.apk`):** Built for Brian's Fire Stick HD on Fire OS 7 (Android 9 / API 28) with universal Fire OS 5–8 (`minSdk = 21`) support. Pure Kotlin (32-bit/64-bit universal), lightweight for 1 GB RAM sticks, zero Google Play Services required.

## Build in GitHub Actions
1. Unzip `TurnersPost-v1.0.2-Final-GitHub-Repo.zip` and upload all files (including `.github/workflows/build-apks.yml`) to a GitHub repository.
2. Open the **Actions** tab and run **Build Turner's Post APKs (Pixel 10 Pro + Fire OS 7 Stick)**.
3. Download **`TurnersPost-APKs`** containing `TurnersPost-Phone.apk` and `TurnersPost-TV.apk`.

## 60-Second One-Time Setup on Brian's Devices

### 1. Brian's Fire Stick HD (Fire OS 7)
1. Turn on **Apps from Unknown Sources** under **Settings -> My Fire TV -> Developer Options**.
2. Sideload `TurnersPost-TV.apk` and open **Turner's Post TV** once (auto-starts on every reboot afterward).
3. Optional bonus: turn on **HDMI CEC Device Control** under **Display & Sounds** so the TV switches to his Fire Stick input automatically when he taps **GREEN (READ)**.

### 2. Brian's Google Pixel 10 Pro
1. Sideload `TurnersPost-Phone.apk`.
2. Unlock restricted settings once: **Settings -> Apps -> Turner's Post -> 3 dots (top right) -> Allow restricted settings**.
3. Open **Turner's Post** and **tap the top `TURNER'S POST` badge 5 times quickly** to open your hidden setup checklist.
4. Tap buttons **1, 2, 3** (Permissions, Notification Access, Battery Unrestricted).
5. Tap **4. Test Emma Voice + Firestick TV** and **5. Load 2 Test Messages** to run a live end-to-end test (Demo 1 safely simulates a full voice reply without sending any real SMS; Demo 2 tests the full-screen Orange 407 Scam Warning).
6. Tap **Return to Brian's Screen**.
