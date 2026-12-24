package dev.prootdesk

/** Stable rejection reasons, independent of the local error message and any private details. */
internal enum class OperationProblem {
    ACKNOWLEDGEMENT, DATA_RISK, RESTART_REQUIRED, RUNNING_REQUIRED, CONTAINER_BUSY, CONTAINER_MISSING,
    SUPERSEDED, UPGRADE_DATA_PENDING, PREDECESSOR_ACTIVE, VOLUME_IN_USE, IMAGE_IN_USE, MAPPING_EXISTS,
    INVALID_PATH, PROTECTED_PATH, INVALID_EXPECTED_DIGEST, REPLACE_REQUIRED,
    QUOTA, HANDLE_LIMIT, UPLOAD_OFFSET, DOWNLOAD_OFFSET, UPLOAD_INCOMPLETE, INVALID_DIGEST, DIGEST_MISMATCH,
    EMPTY_REFERENCE, DOCKER_REFERENCE, OCI_REFERENCE, IMAGE_FORMAT,
}

internal class OperationRejected(val problem: OperationProblem, message: String) : IllegalArgumentException(message)

internal inline fun requireOperation(condition: Boolean, problem: OperationProblem, message: () -> String) {
    if (!condition) throw OperationRejected(problem, message())
}
