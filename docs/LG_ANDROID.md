# LG webOS on Android

OpenTV-Remote connects directly to the TV over your home network. PIN pairing lets you connect when you have no physical remote to approve a prompt. These instructions cover Android.

## Pair from your phone

1. Turn on the TV and connect the phone to the same home network. Select **Find my TV**. If discovery misses the TV, use **Devices → Connect by IP** and enter its local IPv4 address.
2. Select your LG. Check the address and certificate on **Confirm TV identity**. Only continue on your trusted home network. Tap **Trust TV & continue**.
3. Enter every digit from the TV screen, including leading zeros. Tap **Pair with TV**. The app saves the returned pairing key in its encrypted vault. The on-screen code is temporary.
4. If the code expires, choose **Reconnect**. If the TV only supports on-screen approval, select **No code? Approve on the TV instead**.
5. If the TV does not answer, check that it is on, both devices can communicate and LG Connect Apps is enabled if present under Network. Always select the same saved device to reuse pairing.

## Controls

- The toolbar and overflow menu include **Inputs** and, when reported, **Installed apps**. Select an HDMI source directly, use **Show inputs on TV**, or return to live TV.
- Navigate with the arrows and OK. With a pointer connection, use the touchpad to move, tap to click and scroll with two fingers. The remote menu also offers motion control on phones with a gyroscope.
- Volume, mute, channel changes, digits, playback, keyboard input and app shortcuts depend on TV permissions and the active app. Play/pause alternates starting with pause and can get out of sync with another controller.
- Power off requests confirmation. To try waking this TV from standby, first enable **General → Mobile TV On → Turn on via Wi-Fi** if available. After a connection fails with the TV off, tap **Wake TV**, enter the active TV network adapter's MAC address, and wait for reconnection. The app remembers that address and sends a local wake packet only when asked. Some TVs or routers block this. Keep access to the physical power button.

## Connection details

The first TLS connection on port 3001 captures the certificate fingerprint and stops before registration. Confirming it pins the certificate for that TV. A change blocks registration. Check the IP and device before resetting pairing. The phone separately stores the secure and legacy client keys. Legacy mode on port 3000 requires explicit consent and sends its own PIN, key, typed text and controls unencrypted over the LAN. Use the secure option whenever available.

The LG provider uses the local SSAP interface. It uses the TV's pairing response and waits for registration before enabling controls. Navigation uses the secondary pointer resource on the same host, port and transport. Discovery includes LG's webOS second-screen service. The secret store and certificate pinning implementation are shared with Samsung.

## Verification

Run `./android/gradlew -p android testDebugUnitTest assembleDebug lintDebug` from the repository root with JDK 17 and Android SDK 34. On Windows, use `android\gradlew.bat`.

The mock TV tests cover certificate confirmation, PIN submission, credential reuse, separation of secure and legacy sessions, wrong codes, prompt timeout, pointer messages, app and input selection, mute state and wake packet construction. A hardware test runs only if you explicitly set both `WEBOS_TEST_HOST` and `WEBOS_TEST_FINGERPRINT` (64 lowercase hex characters with no separators). This requests a PIN on the specified TV and closes without entering a code, storing a key or sending controls.

An LG 43UK6400PLF running webOS 4.4.3 (firmware 05.50.70) advertised both WebSocket endpoints and PIN, prompt and combined pairing. The TV accepted the PIN request over TLS. A user confirmed that an Android build with this provider paired and worked as a remote. Other models, individual app behavior and wake from standby still need testing.

Protocol references include [Connect SDK pairing](https://github.com/ConnectSDK/Connect-SDK-Android-Core/blob/master/src/com/connectsdk/service/webos/WebOSTVServiceSocketClient.java), [webOS SSAP endpoints](https://github.com/chros73/bscpylgtv/blob/master/bscpylgtv/endpoints.py) and [LG Mobile TV On](https://kr.eguide.lgappstv.com/manual/w18/atsc/Contents/settings/general/mobiletvon_k_u_b/enga/w40__settings__general__mobiletvon_k_u_b__enga.html).
