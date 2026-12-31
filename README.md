# Feejig

Feejig is a continuous glucose monitoring (CGM) companion app for Android and Wear OS. It reads glucose values from
supported CGM sensors over Bluetooth and shows them on the phone and the watch, with alarms, history and statistics.
It is made for families: new installs start in Restricted mode, where only the sensors the family uses can be
added, and changes need a PIN, fingerprint or face unlock.

[Website](https://feejig.com) · [Install guide](https://feejig.com/install) · [Support](mailto:support@feejig.com)

<sub>English · Soomaali</sub>

> [!WARNING]
> **Feejig is not a medical device.** It has not been approved as a medical device by any health authority, and it
> has not been clinically validated. Readings may be wrong, late or missing. Do not
> use Feejig to decide insulin doses or any other treatment, and do not rely on its alarms alone. Always confirm
> readings with the sensor manufacturer's official app or reader, or with a fingerstick meter, and follow the advice
> of your doctor or diabetes team. In an emergency, call your local emergency number.

## What it does

- **Sensors.** Sibionics (GS1, Sibionics 2, GS3) and Sinocare iCan (i3, i6). Each sensor is used for at most about
  15 days and is never restarted or reset to run longer; when it ends it has to be replaced.
- **Restricted mode.** On by default on new installs: PIN (default `1234`, change it on first use) and fingerprint or
  face unlock; only Sibionics and Sinocare sensors can be added.
- **Glucose display.** Dashboard with trend arrow and change, history charts, time in range and other statistics,
  notification and home-screen widgets, Wear OS app and watch face. mg/dL by default, mmol/L available.
- **Alarms.** Low and high alarms, rapid rise and fall, signal loss and sensor end warnings.
- **Activation.** The app is activated once with a code from the shop that supplied it.
- **Updates.** The app checks [feejig.com](https://feejig.com) for new versions and only installs an update that
  is signed with the same key.

## Privacy

Glucose data stays on your phone and watch unless you turn on sharing yourself (for example Nightscout, Health
Connect or copying to another phone). Feejig has no advertising and no tracking. It contacts its own server only to:

- **activate the app:** the activation code and the Android device ID are sent to `marfash.com` once;
- **check for updates:** it downloads the release list from `feejig.com`; nothing about you is sent.

The full [privacy policy](https://feejig.com/privacy) is on the website.

Feejig needs Bluetooth (Nearby devices) to talk to the sensor, notifications for alarms and readings, and the
camera to scan the sensor's code.

## Trademarks and affiliation

Feejig is an independent app. It is **not made, endorsed, supported or affiliated with** Sibionics (Shenzhen
Sibionics Technology), Sinocare, Abbott, Dexcom or any other sensor maker. Sensor and company names are trademarks
of their owners and are used only to say which devices the app works with. For problems with a sensor itself, contact
its manufacturer; for problems with the app, contact [support@feejig.com](mailto:support@feejig.com).

## Built on open source

Feejig is a fork of open-source projects and is released under the same license, the
[GNU General Public License v3.0](LICENSE.txt). This repository is its complete source code.

- **[Juggluco](https://github.com/j-kaltes/Juggluco)** by Jaap Korthals Altes: the original app Feejig is built on
  (GPL-3.0).
- **[JugglucoNG](https://github.com/ctqvva/JugglucoNG)** by [ctqvva](https://github.com/ctqvva) and its
  contributors: the modern Compose interface, sensor drivers, alarms and much more (GPL-3.0). Feejig follows its
  releases.
- **[libjuice](https://github.com/paullouisageneau/libjuice)** by Paul-Louis Ageneau: connections for copying data to
  another phone (MPL-2.0).
- **[LibAscon](https://github.com/TheMatjaz/LibAscon)** by Matjaž Guštin: Ascon cryptography (CC0-1.0).
- Android, Jetpack and other libraries listed in the build files, each under its own license.

Thank you to everyone who built and maintains these projects. Their copyright notices are kept in the source files.

## Building

Requirements: JDK 21, the Android SDK with NDK and CMake, and the libjuice submodule:

```sh
git submodule update --init
./gradlew :Common:assembleMobileRelease :Common:assembleWearRelease -PjugglucoAbi=arm64-v8a
```

Release builds must be signed with the Feejig release key; the in-app updater only accepts updates with the same
signature.

## License and warranty

Copyright © the Juggluco and JugglucoNG authors, and Marfash for the Feejig changes. Licensed under the
[GNU General Public License v3.0](LICENSE.txt).

This program is distributed **"as is", without any warranty**, without even the implied warranty of merchantability
or fitness for a particular purpose, to the extent permitted by law. The authors and contributors are not liable for
any harm, including harm from wrong, late or missing readings or alarms. See the license for details.
