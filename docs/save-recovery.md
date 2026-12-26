# Keep progress across updates

Use the game's own save command, then pause and wait for the pause controls to become available. If you see a save error, keep the app installed and open. Check available storage, clear space outside this app and retry. A save is only durable after its write succeeds.

If the app reports another save in progress, pause the other session and retry after it finishes. A conflicting newer save stays on disk. Export the current progress to a separate document before reopening a game that has changed elsewhere.

For private saves, the app syncs the temporary file, verifies its contents, publishes it by atomic rename and syncs the directory. After a crash it ignores incomplete temporary files and removes them under a writer lock on the next transaction. A document provider controls how exported files are stored. Keep independent backups even after a successful export.

## Before an update

1. Return to the library with your game loaded. In **Saves & States**, export a cartridge backup to a new local document outside the app's private storage. Keep the earlier backup too. The app reads back the document to check it.
2. Keep your original game file. A cartridge backup binds to the exact game bytes and save hardware. A renamed copy works. Another edition or patch can have a different identity.
3. Install the trusted update over the current installation. If Android requires uninstalling the app, stop. Uninstalling or clearing app data deletes local snapshots and private cartridge copies.
4. Open the same game, choose **Use cartridge** if offered, and load your in-game save. Keep the exported backup until you have played, saved again and verified another cold launch.

## Recovery

Use **Export recovery copy** to select an earlier dated backup. Automatic rotation keeps up to five distinct previous cartridge payloads after a successful write. Identical retry backups share one file. A failed write can leave one extra automatic backup until a successful retry. Before the first load of an existing cartridge save on an engine revision, the app retains a separate validated copy. Copies made before imports and restores are also separate. Identical restore backups share a file.

With a healthy cartridge, select the cartridge import action and choose a matching `.gbsv` document. A successful import restarts the game so its old working memory cannot overwrite the restored data. If opening the game reports damaged cartridge data, select the affected game again and use the restore action for a matching backup. Damaged copies are retained for investigation. A legacy raw save has no game identity or checksum. Only use the explicit legacy import with a known matching backup.

## Snapshots and rewind

**Snapshots & rewind** shows three manual slots and one automatic pause checkpoint. Confirm replacement after checking the slot, time and picture. The automatic checkpoint is only offered when cartridge progress still matches. The game may have a newer in-game save than an earlier snapshot. Loading that snapshot and continuing can roll back progress.

### Recover a damaged manual slot

After replacing a manual snapshot, the app keeps the previous generation. If the newer file is missing or fails its integrity check, open **Snapshots & rewind** with the same game and engine. Check the picture and time under **Previous copy**, choose **Recover previous copy**, then confirm. Cancel leaves both files untouched.

Recovery checks the game, engine, slot and both file versions again. It tests the snapshot in a separate emulator instance, keeps the damaged file and repairs only the selected slot. Your current session and cartridge progress stay unchanged. Choose **Load** separately to return to the recovered position. If the copy is also damaged or incompatible, keep the app installed and use another slot or your in-game save.

### Compatibility and limits

Snapshots are specific to the engine revision. After an engine update, continue from your cartridge save. Automatic checkpoints and slots from another engine are kept separate. The original locked engine cannot restore 128 KiB Flash snapshots, so use cartridge saves for these games. Rewind is opt-in per session. Engines that share the cartridge across rewind points support games up to 32 MiB. Older engines retain a 2 MiB limit. It captures every 120 completed frames with an 8 MiB limit and at most 12 points. Slow capture disables rewind. Going back discards subsequent points.

Keep all exports private. New app snapshot documents omit the embedded game file, but game memory and private progress remain. Older native state documents can contain the entire game. Import those only from your own trusted storage. Never attach game files, backups or snapshots to public issues.
