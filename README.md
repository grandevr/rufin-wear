<img src="docs/icon.png" width="80" alt="">

# Rufin Wear

Control [Rufin](https://github.com/rufin-app/rufin) from your Wear OS watch.

![The player, the library, an album, and another device being controlled](docs/screens.png)

- Play, pause, skip and change the volume with the crown
- Browse your playlists and library, or search, and play what you pick on your phone
- Control the other devices in your Rufin Connect profile, or move their music to your phone
- Open the queue, mark favorites, and set shuffle, repeat or a sleep timer
- Add a tile for quick access from the watch face

## Set up

You need Rufin on your Android phone and a watch with Wear OS 3 or later.

1. Install the phone app on your phone and the watch app on your watch. Use the same version of both.
   You can put the watch app on your watch straight from your phone with [Wear Installer 2](https://freepoc.org/wear-installer-2-help-page/) (choose **Custom APK**), or from a computer with `adb install`.
2. In Rufin, open the **Controller** page and turn on **Enable Controller**.
3. Open Rufin Wear on your phone. It shows a six-digit code.
4. In Rufin, choose **Approve** next to **Quick Connect** and enter the code.

Then open Rufin Wear on your watch.

## Tips

- Swipe left from the player to reach your library.
- Drag along the ring around the play button to move through the song.
- Swipe up from the player for volume, shuffle and more.
- Hold the next or previous button to skip 20 seconds.
- Open **More**, then **Settings**, to make the swipe up open the queue instead, or to change how far holding a button skips.
- Hold a song, album or playlist to play it next or add it to the queue.
- Tap the devices button to choose what you control.

## Good to know

- Music plays on your phone or your other devices, not on the watch. Keep your phone nearby.
- Music you pick from the library always plays on your phone.

## Why is there no progress bar for my other devices?

When you press play on your computer, your computer is in charge of the music. Rufin tells your phone and watch which song is playing there, but not how far along it is.

You can still hold next or previous to skip. The app pauses the music for a moment to find out where the song is, then skips and carries on. Rufin only shares this while your phone isn't playing anything itself.

To get the progress bar and normal seeking, let your phone take charge: open **More** and tap **Take over**. The sound stays on your computer. This needs Rufin 0.23.0 or later on both devices.

This is about who controls the music, not where it comes from. It works the same if your devices stream from a server such as Navidrome.

Rufin Wear is an independent project and is not made by the Rufin team.
