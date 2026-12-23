# Rufin Wear

A Wear OS remote for [Rufin](https://github.com/rufin-app/rufin). It controls playback on your phone and on the other
devices in your Rufin Connect profile, and picks music from your library and playlists.

It is an independent project and not part of Rufin.

## Install

You need Rufin on an Android phone (8 or later), and a watch with Wear OS 3 or later paired to that phone.

1. Install `rufin-wear-phone.apk` on the phone.
2. Install `rufin-wear-watch.apk` on the watch: turn on wireless debugging in the watch's developer options, then
   `adb pair <address shown while pairing>`, `adb connect <address>` and `adb -s <address> install rufin-wear-watch.apk`.
3. In Rufin on the phone, open the Controller page and switch on Enable Controller. "Allow remote connections" can stay off.
4. Open Rufin Wear on the phone. It shows a six-digit code; approve it in Rufin under Quick Connect.

Both apps have to come from the same build. They share an application ID and a signing key, and Wear OS lets only such
apps talk to each other.

## Use

- The player is the first screen. The crown turns the volume.
- Swipe left for the library: search, home, playlists, albums, artists and the rest.
- Tap to play. Hold for play next and add to queue.
- The buttons at the bottom open the devices, the queue, and more (favorite, shuffle, repeat, seek, sleep timer, Auto DJ).
- Pick a device to control it instead of the phone. The phone button then moves its queue to the phone.
- There is a tile with the transport.

## What it cannot do

- Rufin Connect tells what another device plays, but not its position, volume or queue. The player shows no progress for
  such a device, and the first turn of the crown starts from a volume of 20%.
- Music picked in the library always plays on the phone.
- Sending the phone's playback to another device needs a Rufin newer than 0.22.0. The choice appears once Rufin offers it.
- The watch does not play music itself, and it needs the phone in reach.

## How it works

    watch app  <- Wear Data Layer ->  phone app  <- HTTP on 127.0.0.1 ->  Rufin  <- Rufin Connect ->  other devices

| Module | What it is |
| --- | --- |
| `protocol` | The messages between the two apps |
| `relay` | Answers them from Rufin's Controller API; plain Kotlin, no Android |
| `mobile` | The phone app: setup, and a service the watch wakes |
| `wear` | The watch app and the tile |

## Build

`./gradlew :mobile:assembleRelease :wear:assembleRelease` with JDK 21 and the Android SDK.

`signing/debug.keystore` is a public key for test builds. Anyone with this repository can sign with it, so use a key of
your own before you publish the apps.

## Test

Without a Rufin, `./gradlew test` runs what needs none and skips the rest. For the live tests, run two Rufins paired in one
Rufin Connect profile, whose libraries hold the albums and the playlist the tests name, and set:

    RUFIN_LIVE_URL=http://127.0.0.1:1717        RUFIN_LIVE_TOKEN=...
    RUFIN_LIVE_PEER_URL=http://127.0.0.1:1818   RUFIN_LIVE_PEER_TOKEN=...

The tests change what those Rufins play. They save a picture of each screen to `wear/build/screens`.
