package dev.rufinwear.wear

import dev.rufinwear.protocol.Problem

/** A trouble as a screen tells it: what is wrong, and what to do about it. */
data class Told(val title: String, val text: String, val onPhone: Boolean)

fun Trouble.told(): Told = when (this) {
    Trouble.NoPhone -> Told("Phone not found", "Bring your phone closer and install Rufin Wear on it.", false)
    Trouble.NoAnswer -> Told("No answer", "Open Rufin Wear on your phone once, then try again.", false)
    is Trouble.Rufin -> when (problem) {
        Problem.NotApproved -> Told("Approve on phone", "Rufin has to allow this app once.", true)
        Problem.NotRunning -> Told("Rufin isn't reachable", "Open Rufin and check that its Controller is on.", true)
        Problem.NotInstalled -> Told("Rufin is missing", "Install Rufin on your phone.", true)
        Problem.NoSource -> Told("No music yet", "Add a music source in Rufin.", false)
        Problem.NoMusicServer -> Told("Sign in on phone", "Open Rufin Wear on your phone and set up “Listen without your phone”.", true)
        Problem.MusicServerAway -> Told("Music server away", "Your phone can't reach it right now.", false)
        Problem.SongRefused -> Told("Song not available", "The music server didn't send it.", false)
        Problem.Failed -> Told("Rufin reported a problem", message.ifEmpty { "Try again." }, false)
    }
}

/** The same in one line, for an action that failed while the rest works. */
fun Trouble.line(): String = told().let { if (this is Trouble.Rufin && problem == Problem.Failed) it.text else it.title }

fun time(ms: Long): String = (ms / 1000).let { s ->
    if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}
