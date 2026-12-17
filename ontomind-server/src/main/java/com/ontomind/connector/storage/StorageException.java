package com.ontomind.connector.storage;

/**
 * 存储异常
 */
public class StorageException extends Exception {

    private final StorageErrorCode errorCode;

    public StorageException(String message) {
        super(message);
        this.errorCode = StorageErrorCode.GENERIC_ERROR;
    }

    public StorageException(String message, Throwable cause) {
        super(message, cause);
        this.errorCode = StorageErrorCode.GENERIC_ERROR;
    }

    public StorageException(StorageErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public StorageException(StorageErrorCode errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    public StorageErrorCode getErrorCode() {
        return errorCode;
    }

    /**
     * 存储错误码
     */
    public enum StorageErrorCode {
        GENERIC_ERROR,
        CONFIGURATION_ERROR,
        CLIENT_INITIALIZATION_ERROR,
        UPLOAD_FAILED,
        DOWNLOAD_FAILED,
        DELETE_FAILED,
        FILE_NOT_FOUND,
        ACCESS_DENIED,
        STORAGE_UNAVAILABLE
    }
}