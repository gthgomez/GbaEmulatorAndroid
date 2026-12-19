# Playing on a phone

Open a permitted local game from the library. Tap **Pause** or use the Android Back gesture to open the menu. While the menu is open, gameplay stops and the app flushes cartridge data. Wait for the progress bar to disappear before loading a snapshot, restarting or returning to the library. If a save warning appears, preserve your current session and check free space before retrying.

- **Speed** changes the setting for this game. At 1×, hold the double arrow for temporary 2× and release to return to normal. Actual speed depends on the device. Max runs muted.
- **Sync**, **Steady Music** and **Mute** control audio. Use 1× and Sync for a first sound check.
- **Integer scaling** uses whole pixel multiples when space permits. The optional LCD filter adds scanlines at 2× display scale or above.
- **Touch layout & feedback** applies separately to portrait and landscape. Adjust size, distance from the edges, vertical position and opacity. Try the preview before resuming. Feedback follows Android system settings. Reset layout restores only the current orientation.
- **Controller mapping** works with Android gamepad events over USB or Bluetooth. Choosing an assigned button swaps the two assignments. The hat follows D-pad remapping. The left stick always controls movement. Increase the dead zone for stick drift. Mappings apply to all connected pads.
- Hide touch controls for controller play. The top corner pause button and Back still open the menu.
- **Snapshots & rewind** contains local state controls. Use an in-game save and export a separate backup before updates. See [save recovery](save-recovery.md).

## Quick phone check

1. Use a disposable game save. Move diagonally by holding a corner between two arrows. Keep moving while pressing A and a shoulder. Release all fingers. The direction and actions should stop.
2. Hold an action, switch apps, then return. Verify it released and a fresh tap works. Repeat while rotating. Try Back and Resume. Restart should require a second confirmation.
3. In both orientations, check the picture stays 3:2, the camera cutout leaves controls reachable, and swiping from an edge can still reveal Android navigation. Try a larger system font and scroll the pause menu to the last option.
4. If available, pair a controller. Remap A to a spare button, then press it. Disconnect while moving and reconnect. Movement should stop on disconnect. A fresh input should work without restarting.
5. Compare the same section at 1× with each display option. Listen for repeated gaps through the phone speaker and a headset. Record the orientation, settings and observed behavior with the [diagnostics](diagnostics.md) report.

Synthetic input and hosted Android tests do not establish physical touch latency, vibration strength, controller behavior or sound quality.

## Cartridge clock and restarts

On a core with calendar input, starting a cartridge marked with the standard
`SIIRTC_V` library signature sets its clock to the phone's local date and time.
This also applies when restarting a cartridge. Older cores keep their original
behavior. A phone year outside 2000–2099 uses the core's default clock.
Cartridges without the marker gain no clock.

Time follows emulated cycles while playing. Pausing freezes the clock and
fast-forward speeds it up. Snapshots and rewind restore the saved time exactly.
A fresh cartridge start samples local time again. A change of time zone,
manual edits to the guest clock or extended fast-forward can therefore make
time go backward relative to a previous save. The cartridge backup contains
only game data and cannot preserve a clock offset.

To check an owned game with a visible clock, use disposable progress at 1×.
Record the in-game time and any clock warning, save in the game and pause.
Close the app and wait several minutes. Relaunch the same game and choose
**Use cartridge** if prompted. Check whether the in-game clock advanced and
whether the warning appeared. A snapshot resume tests a different behavior.
No retail clock warning has been verified as resolved.
