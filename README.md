# QuadSplit

An LSPosed module that shows up to four apps in split screen on the unfolded Pixel Fold. The
stock split screen for two apps stays as it is.

## Requirements

- An unfolded Pixel Fold on Android 17. Only the Pixel 10 Pro Fold has been tested.
- LSPosed with API 102

Install the APK from [Releases](https://github.com/midori01/QuadSplit/releases), enable the
module and restart the phone. Its scope is fixed: System UI and the Pixel Launcher.

## Start

- In Recents, tap an app's icon and choose **4-app split**. Tap the cards of the other apps,
  then **Start**. **Last apps** brings back the previous set.
- Or open the menu under the handle at the top of an app and tap the grid button. That app is
  then the first pick.

Two to four apps work. With three, one of them gets a whole side.

## Use

- Drag a line, or the crossing, to change the sizes. They are remembered for each number of apps.
- Drag a line to the edge to close the apps on that side.
- Double tap a line to swap the two apps beside it. On the crossing, this turns four apps round
  or swaps the two sides of three.
- The apps move up for the keyboard.
- The split screen comes back after folding and unfolding, unless something else was opened.

## Limits

The module hooks internal classes of System UI and the Pixel Launcher, so a system update can
break it until it is adapted.

## Build

`bash build.sh` needs JDK 17, `zip`, the Android 37.0 platform in `$ANDROID_HOME`, and the build
tools (`aapt2`, `d8`, `zipalign`, `apksigner`) in `PATH`. It creates a signing key on the first
run, or uses the one in `KEYSTORE`.

## License

[MIT](LICENSE). `libs/libxposed-api-102.jar` is the
[libxposed API](https://github.com/libxposed/api), under the Apache License 2.0.
