# Alarm fallback sound

Drop a short (~3-10 second), loud, looping-friendly audio file here named `alarm_fallback.ogg`
(or .mp3 / .m4a). This file is used as a fallback when the device has no
default alarm ringtone set via `RingtoneManager.TYPE_ALARM`.

Recommended: 16-bit PCM, 44.1 kHz, mono, with a strong onset (~0-30 ms attack)
to ensure perceived loudness.

A safe royalty-free choice is any of the Android "Oxygen" alarm tones — but
those are not redistributable. For testing, a 1 kHz sine tone at -6 dBFS works.

If no file is placed here, the app falls back to `ToneGenerator.TONE_PROP_BEEP`
which is louder than silence but should still be replaced for production.
