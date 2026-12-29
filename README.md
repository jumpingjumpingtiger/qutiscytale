# Qutiscytale

Qutiscytale is a LAN-first messaging app built with Expo SDK 56, React Native
and native Android modules. It supports local discovery, private and group
messages, public plaza posts and local file transfer.

## Build

Install Node.js, the Android SDK, a compatible JDK and Python 3. Then run

```sh
npm ci
npx expo prebuild --platform android
cd android
./gradlew :app:assembleRelease
```

The native modules require an Android build. Expo Go cannot run them.
For a configured EAS project, build with `npm run build:preview` or
`npm run build:production`. AdMob settings are supplied by EAS environments
through `ADMOB_ANDROID_APP_ID`, `ADMOB_BANNER_UNIT_ANDROID` and
`ADMOB_REWARDED_UNIT_ANDROID`. For local builds using those settings, use
`eas env:exec preview` to run the build command.

## Source layout

- `src/` contains routes, UI and application services.
- `modules/chat-thread/` contains native Android UI.
- `modules/lan-transport/` contains Android LAN transport.
- `plugins/` and `scripts/` contain build configuration and helpers.

## License

Original project code is available under GPL-3.0-or-later. Third-party code
retains its own notices and terms. Read [LICENSING.md](LICENSING.md) and
[LICENSE](LICENSE) before distributing builds.
