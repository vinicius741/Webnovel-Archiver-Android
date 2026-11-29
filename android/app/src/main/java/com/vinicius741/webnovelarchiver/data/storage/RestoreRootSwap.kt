package com.vinicius741.webnovelarchiver.data.storage

import timber.log.Timber
import java.io.File

/** The live root's folder of backups the user created; a restore keeps it (see [carryOverBackups]). */
internal const val BACKUPS_DIR_NAME = "backups"

private const val PARTIAL_BACKUP_PREFIX = ".restore-partial-"

/**
 * Moves the files in the pre-restore [snapshot]'s backups folder into the committed [liveRoot].
 * A full backup does not contain the backups folder, so without this a restore deleted every
 * backup the user had made, including the ones the Data & backup list still promised to keep.
 *
 * Idempotent, so startup recovery can finish a carry-over a process death interrupted: a file
 * already in the live folder was moved there whole (a rename, or a copy to a temporary name that
 * is renamed only once complete), and leftover temporary copies are discarded first.
 *
 * @return false when a file could not be moved; the caller then keeps the snapshot.
 */
internal fun carryOverBackups(
    files: RestoreFileOperations,
    snapshot: File,
    liveRoot: File,
): Boolean {
    val entries = File(snapshot, BACKUPS_DIR_NAME).listFiles() ?: return true
    val target = File(liveRoot, BACKUPS_DIR_NAME)
    return try {
        target.mkdirs()
        target.listFiles { file -> file.name.startsWith(PARTIAL_BACKUP_PREFIX) }.orEmpty().forEach { files.deleteTree(it) }
        entries.forEach { entry ->
            val destination = File(target, entry.name)
            if (destination.exists() || files.rename(entry, destination)) return@forEach
            val partial = File(target, PARTIAL_BACKUP_PREFIX + entry.name)
            files.copyTree(entry, partial)
            check(files.rename(partial, destination)) { "Could not move a copied backup into place" }
        }
        true
    } catch (error: java.io.IOException) {
        Timber.w(error, "Could not keep the existing backups across a restore")
        false
    } catch (error: IllegalStateException) {
        Timber.w(error, "Could not keep the existing backups across a restore")
        false
    }
}

internal interface RestoreFileOperations {
    fun rename(
        source: File,
        destination: File,
    ): Boolean = source.renameTo(destination)

    fun copyTree(
        source: File,
        destination: File,
    ) {
        check(source.copyRecursively(destination, overwrite = true)) {
            "Could not copy ${source.name} to ${destination.name}"
        }
    }

    fun deleteTree(file: File): Boolean = file.deleteRecursively()
}

internal object DefaultRestoreFileOperations : RestoreFileOperations

/** Filesystem transaction primitive used by full restore and fault-injected JVM tests. */
internal class RestoreRootSwap(
    internal val files: RestoreFileOperations = DefaultRestoreFileOperations,
) {
    /**
     * Runs the staged-root swap. [onPhase] records each phase into the caller's durable journal
     * so a process death between moves is recoverable at next startup; it is invoked at:
     * old-root-moved (after the live root lands on the snapshot), committed (after the new root is
     * installed and initialized, BEFORE snapshot cleanup — a leftover snapshot after this point
     * must never be restored over the committed root).
     */
    fun swap(
        source: File,
        liveRoot: File,
        snapshot: File,
        initializeRoot: () -> Unit,
        onPhase: (RestoreTransactionJournal.Phase) -> Unit = {},
    ) {
        check(liveRoot.exists()) { "Live storage root is missing before restore" }
        check(source.exists()) { "Staged restore root is missing" }
        if (snapshot.exists()) {
            val contents = snapshot.listFiles() ?: error("Could not inspect the previous restore snapshot")
            check(contents.isEmpty()) {
                "A previous restore snapshot still requires recovery"
            }
            check(files.deleteTree(snapshot)) { "Could not clear the previous empty restore snapshot" }
            check(!snapshot.exists()) { "Could not clear the previous restore snapshot" }
        }
        check(files.rename(liveRoot, snapshot)) { "Could not create the required pre-restore snapshot" }
        check(snapshot.exists() && !liveRoot.exists()) {
            "Pre-restore snapshot rename did not complete"
        }
        onPhase(RestoreTransactionJournal.Phase.OLD_ROOT_MOVED)

        if (files.rename(source, liveRoot)) {
            check(liveRoot.exists() && !source.exists()) { "Restore root rename did not complete" }
        } else {
            check(!liveRoot.exists()) { "Restore rename failed after creating a partial live root" }
            files.copyTree(source, liveRoot)
            check(liveRoot.exists()) { "Restore copy did not create the live root" }
            check(files.deleteTree(source) && !source.exists()) { "Could not remove copied restore staging root" }
        }
        initializeRoot()
        check(liveRoot.exists()) { "Live storage root is missing after restore initialization" }
        // The commit point: everything after this is cleanup of the old snapshot. A failure or
        // process death during cleanup must not turn a successful commit into a rollback.
        onPhase(RestoreTransactionJournal.Phase.COMMITTED)
        // A snapshot whose backups could not be carried over stays, with the COMMITTED journal,
        // so startup recovery retries the carry-over before it deletes the snapshot.
        if (carryOverBackups(files, snapshot, liveRoot)) files.deleteTree(snapshot)
    }

    /**
     * Moves the snapshot back over the live root. [onPhase] receives `ROLLED_BACK` once the live
     * root holds the snapshot's data, before the snapshot is deleted, so a death during that
     * delete is never mistaken for an unfinished swap.
     */
    fun rollback(
        liveRoot: File,
        snapshot: File,
        initializeRoot: () -> Unit,
        onPhase: (RestoreTransactionJournal.Phase) -> Unit = {},
    ): Boolean {
        if (!snapshot.exists()) return false
        return runCatching {
            val contents = snapshot.listFiles() ?: error("Could not inspect the restore snapshot")
            check(contents.isNotEmpty()) { "Restore snapshot is empty" }
            if (liveRoot.exists()) {
                check(files.deleteTree(liveRoot) && !liveRoot.exists()) {
                    "Could not remove the incomplete live root"
                }
            }
            if (files.rename(snapshot, liveRoot)) {
                check(liveRoot.exists() && !snapshot.exists()) { "Snapshot rollback rename did not complete" }
            } else {
                check(!liveRoot.exists()) { "Rollback rename failed after creating a partial live root" }
                files.copyTree(snapshot, liveRoot)
                check(liveRoot.exists()) { "Snapshot rollback copy did not create the live root" }
            }
            onPhase(RestoreTransactionJournal.Phase.ROLLED_BACK)
            initializeRoot()
            check(liveRoot.exists()) { "Live storage root is missing after rollback initialization" }
            if (snapshot.exists()) {
                check(files.deleteTree(snapshot) && !snapshot.exists()) {
                    "Could not remove the snapshot after rollback"
                }
            }
        }.isSuccess
    }
}
