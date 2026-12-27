<img src="docs/icon.png" width="80" alt="">

# Rufin Wear

Control [Rufin](https://github.com/rufin-app/rufin) from your Wear OS watch.

![The player, the player with all its buttons, the settings, the lyrics, two views of the library, an album, the queue, music saved on the watch, the list of devices, another device being controlled, and the playback menu](docs/screens.png)

- Play, pause, skip and change the volume with the crown
- Follow the lyrics, line by line or word by word
- Browse your playlists and library, or search, and play what you pick on your phone
- Save music to your watch and listen without your phone
- Control the other devices in your Rufin Connect profile, or move their music to your phone
- Change the queue, save the current song to a playlist, mark favorites, and set shuffle, repeat or a sleep timer
- Start your favorite albums and playlists with one tap from a tile
- Add a tile with the playback buttons next to your watch face

## Set up

You need Rufin on your Android phone and a watch with Wear OS 3 or later.

1. Get both apps from the [latest release](https://github.com/grandevr/rufin-wear/releases/latest) and install the phone app.
2. In Rufin, open the **Controller** page and turn on **Enable Controller**.
3. Open Rufin Wear on your phone. It shows a six-digit code.
4. In Rufin, choose **Approve** next to **Quick Connect** and enter the code.
5. Back in Rufin Wear, install the watch app: turn on **Wireless debugging** on your watch and tap **Install**. The first time, it asks for a pairing code, which your watch shows under **Pair new device**. If it can't find your watch, it also asks for the address next to the code.

Then open Rufin Wear on your watch.

Installing from the phone app needs Android 10 or later. You can also install the watch app with [Wear Installer 2](https://freepoc.org/wear-installer-2-help-page/) or `adb install`. Use the same version on both.

## Listen without your phone

You can save albums, playlists and songs to your watch and play them there through Bluetooth headphones.

1. In Rufin Wear on your phone, find **Listen without your phone**. What it asks for depends on where Rufin plays from:
   - **Navidrome, Subsonic, Jellyfin or Emby:** your password. It isn't stored.
   - **Plex:** nothing, but Plex allows this only with Plex Pass.
   - **WebDAV or SMB shares:** the password of the share, which is kept on your phone.
   - **Music on your phone:** permission to read it.
2. On your watch, hold an album, playlist or song and choose **Save to watch**, or open an album or playlist and tap the download button.
3. Your saved music is under **On this watch** in the library, and it is offered when your phone is out of reach.

- Saving is much faster when your watch is on Wi-Fi and can reach your server. Otherwise the songs come over your phone, which takes a while for a whole album. Songs from shares and from your phone always do.
- Songs from Rufin's plugins and from your other devices can't be saved, because Rufin doesn't pass them on.
- Lyrics are saved too, where there are any.
- If a playlist changed, open it under **On this watch** and tap **Check for changes**.
- Choose between smaller files and better sound in **Settings**.
- To switch between your watch and your phone, tap the devices button.

## Updates

The phone app tells you when a new version is out. Update the phone app from there, open it again, and let it update the watch app. For that, turn on **Wireless debugging** on your watch again and keep the watch unlocked. You don't need to pair again.

## Tips

On the player, swipe to get around:

| Swipe | Opens |
| --- | --- |
| Up | The queue |
| Left | Your library, with Settings at the bottom |
| Right | Lyrics |
| Down | The playback menu: volume, shuffle and more |

- Swipe up, right and down can be changed in **Settings**. Swiping left always opens the library.
- The volume button opens a bar along the edge. Drag or tap it, or turn the crown.
- In **Settings** you can choose which buttons the player shows. Favorite, shuffle and repeat are among them, and only shuffle starts on. Lyrics and queue start off, as a swipe opens them.
- Swipe down to leave the queue, or up to leave the playback menu, once you reach the end of the list.
- In the queue, swipe a song to the left to remove it. You have a few seconds to undo. A shorter swipe shows two buttons: remove it, or move it up.
- Hold a song in the queue for more, such as playing it next.
- To save the current song, open the playback menu and tap **Add to playlist**.
- The top of the library shows what you played last. It comes from **Recently played** on Rufin's Home page, so it disappears if you hide that there.
- To close the app, press your watch's back button. To return from the library or the lyrics, swipe the other way.
- Drag along the ring around the play button to move through the song. A lighter arc shows where you'll land.
- The ring spins while a song is loading.
- Tap a line of the lyrics to jump to it.
- Hold the next or previous button to skip 20 seconds. You can change the length in **Settings**, and the playback menu uses the same one.
- Hold a song, album or playlist to play it next, add it to the queue, or play it on another device.
- Hold an album or playlist and choose **Pin to tile** to put it on the **Rufin favorites** tile. It holds four.
- Tap the devices button to choose what you control.

## Good to know

- Music you pick from the library plays on your phone or your other devices, so keep your phone nearby. Only music you saved to the watch plays on the watch.
- What you play from the watch isn't counted in your listening history.
- Music you pick from the library plays wherever your phone's music plays, which is the phone itself unless you choose another device. After **Play on…**, your phone stays with that device until you choose another under **Devices**.
- Lyrics come from Rufin. For music another device plays on its own, they are looked up on [LRCLIB](https://lrclib.net), unless you turned off online lyrics or use private mode in Rufin. Tap the line you hear and they follow along.

## Why is there no progress bar for my other devices?

When you press play on your computer, your computer is in charge of the music. Rufin tells your phone and watch which song is playing there, but not how far along it is.

You can still hold next or previous to skip. The app pauses the music for a moment to find out where the song is, then skips and carries on. Rufin only shares this while your phone isn't playing anything itself.

To get the progress bar and normal seeking, let your phone take charge: open **More** and tap **Take over**. The sound stays on your computer. This needs Rufin 0.23.0 or later on both devices.

This is about who controls the music, not where it comes from. It works the same if your devices stream from a server such as Navidrome.

Rufin Wear is an independent project and is not made by the Rufin team.

## License

Rufin Wear is open source under the same license as Rufin, [GPL-3.0-or-later](LICENSE). Its icon is based on [Rufin's icon](https://github.com/rufin-app/rufin) by [Commenter25](https://commenter.cc) and is licensed under [CC BY-SA 3.0](https://creativecommons.org/licenses/by-sa/3.0/).
