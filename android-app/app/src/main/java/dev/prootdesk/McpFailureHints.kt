package dev.prootdesk

import kotlinx.coroutines.TimeoutCancellationException

internal const val RESTORE_NAME_HINT = "A container with this name already exists. Choose a different name."
internal const val MAPPING_RECOVERY_HINT =
    "A mapping source is missing, has the wrong type or uses a symbolic link. Restore the original file or directory, " +
        "or stop the container and repair the mapping in More > Edit configuration."

private const val INVALID_PATH_HINT = "Use an absolute container path without parent traversal, backslashes or line breaks."
private const val PROTECTED_PATH_HINT = "This operation is restricted. Choose a path outside virtual system directories and avoid changing root or mount points."
private const val RECOVERY_HINT = "Data recovery or upgrade preparation is incomplete. Check upgrade_tasks_list and verify the data in the app before proceeding."

// Only allow fixed, reviewed hints across the protocol boundary. Never return an exception's message.
internal fun Exception.mcpHint(tool: String? = null): String? = when {
    this is TimeoutCancellationException -> "Transfer timed out. Check existing containers and images before retrying."
    this is TransferUnavailable -> "Transfer unavailable or expired. Check the transferId and any committed results before starting a new transfer."
    this is ArchiveSizeExceeded -> "Archive exceeds the 512 MiB MCP limit. Use the app file picker."
    this is RestoreNameConflict -> RESTORE_NAME_HINT
    this is BackupConflict -> "Stop the container and other containers sharing its data before backup."
    this is ShellUnavailable && tool == "terminal_open" -> problem.description
    this is OperationRejected -> problem.hint()
    this is BrowserFileFailure && tool != null -> fileHint(hint, tool)
    generateSequence<Throwable>(this) { it.cause }.take(8).any { it is MappingSourceUnavailable } -> MAPPING_RECOVERY_HINT
    else -> null
}

private fun OperationProblem.hint(): String = when (this) {
    OperationProblem.ACKNOWLEDGEMENT -> "Write refused. Review the change and set acknowledged=true only with explicit approval."
    OperationProblem.DATA_RISK -> "Review external and unmounted data risks before confirming acknowledgedDataRisk=true."
    OperationProblem.RESTART_REQUIRED -> "The container is running. Stop it first or explicitly approve interruption with restart=true."
    OperationProblem.RUNNING_REQUIRED -> "A running container is required. Check containers_list and start the intended container before opening a terminal or executing a command."
    OperationProblem.CONTAINER_BUSY -> "The container is already running or still exiting. Check containers_list and wait for cleanup before starting it again."
    OperationProblem.CONTAINER_MISSING -> "Container unavailable. Check the current ID in containers_list."
    OperationProblem.SUPERSEDED -> "An upgrade replaced this container. Check supersededById in containers_list. To switch back, review the data and request upgrade_rollback on the candidate."
    OperationProblem.UPGRADE_DATA_PENDING -> RECOVERY_HINT
    OperationProblem.PREDECESSOR_ACTIVE -> "The original container is active. Check upgradeFromId in containers_list and stop the original before starting the candidate."
    OperationProblem.VOLUME_IN_USE -> "A current or previous container configuration references this volume. Check volumes_list and mounts_list. Removal requires zero references."
    OperationProblem.IMAGE_IN_USE -> "A container still references this image. Check imageId in containers_list. Stopping the container keeps the reference."
    OperationProblem.MAPPING_EXISTS -> "A mapping source already exists. Check mapping_sources_list and choose an unused path. A failed import requires a new upload."
    OperationProblem.INVALID_PATH -> INVALID_PATH_HINT
    OperationProblem.PROTECTED_PATH -> PROTECTED_PATH_HINT
    OperationProblem.INVALID_EXPECTED_DIGEST -> "Use the full 64-digit hexadecimal sha256 from file_read as expectedSha256."
    OperationProblem.REPLACE_REQUIRED -> "expectedSha256 requires overwrite=true. Read and review the current file before approving replacement."
    OperationProblem.QUOTA -> "Transfer quota exceeded. Check the 512 MiB file and 1 GiB total limits and remove unused handles with transfer_remove."
    OperationProblem.HANDLE_LIMIT -> "Four transfer handles are in use. Release an unused handle with transfer_remove."
    OperationProblem.UPLOAD_OFFSET -> "Invalid offset or sealed upload. Check transfer_status. Append only while UPLOADING, using size as the next offset and staying within expectedSize."
    OperationProblem.DOWNLOAD_OFFSET -> "Check transfer_status. Read only a READY download, starting at offset zero or the previous nextOffset, up to size."
    OperationProblem.UPLOAD_INCOMPLETE -> "Upload incomplete. Check transfer_status and resume at offset size until size equals expectedSize."
    OperationProblem.INVALID_DIGEST -> "Supply the full file SHA-256 as 64 lowercase hexadecimal digits."
    OperationProblem.DIGEST_MISMATCH -> "Upload SHA-256 mismatch. Verify the original bytes and digest, then start a new upload with transfer_upload_begin."
    OperationProblem.EMPTY_REFERENCE -> "Omit a blank reference and start a new upload."
    OperationProblem.DOCKER_REFERENCE -> "Docker-save selection failed. Use an existing RepoTag matching exactly one image, or omit reference for a single image. Start a new upload."
    OperationProblem.OCI_REFERENCE -> "OCI selection failed. Use an existing OCI tag or descriptor digest, or omit reference for a single index entry. Start a new upload."
    OperationProblem.IMAGE_FORMAT -> "Unrecognized image archive. Upload a Docker-save or OCI image archive. Use container_restore for a ProotDesk container backup."
}

private fun fileHint(hint: Int, tool: String): String? = when (hint) {
    R.string.files_changed -> if (tool == "file_write")
        "File changed or expectedSha256 did not match. Use file_read and compare the current content and sha256 before retrying. Do not overwrite unseen changes."
        else "The file or directory changed. Refresh files_list and review the current contents before retrying."
    R.string.files_exists -> "Destination already exists. Check files_list and choose an unused path."
    R.string.files_missing -> "Path missing. Refresh files_list and verify the parent directory and mounts."
    R.string.files_denied -> "Access denied. Check file permissions and whether the destination is read-only."
    R.string.files_nonempty -> "Directory is not empty. Inspect its contents with files_list before deciding what to remove."
    R.string.files_cross_mount -> "Renaming across mounts is unsupported. Choose a destination on the same mount."
    R.string.files_protected -> PROTECTED_PATH_HINT
    R.string.files_restore -> RECOVERY_HINT
    R.string.files_busy -> "Another operation is using this path. Wait for it to finish and refresh files_list."
    R.string.files_space -> "Free up storage on the device before retrying."
    R.string.files_size -> "Check the file size limit. Replacement requires an existing regular file of at most 10 GiB."
    R.string.files_type -> "Check the entry type in files_list. Verify which paths must be files or directories."
    R.string.files_path -> INVALID_PATH_HINT
    else -> null
}
