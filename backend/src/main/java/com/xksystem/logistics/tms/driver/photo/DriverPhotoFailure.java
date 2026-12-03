package com.xksystem.logistics.tms.driver.photo;

/** A bounded photo/storage failure; never includes file contents or provider paths. */
public final class DriverPhotoFailure extends RuntimeException {
    private final String code;
    private final int status;

    private DriverPhotoFailure(String code, int status, String message) {
        super(message);
        this.code = code;
        this.status = status;
    }

    public String code() { return code; }
    public int status() { return status; }

    public static DriverPhotoFailure invalid() {
        return new DriverPhotoFailure("INVALID_PHOTO", 422, "照片格式、內容或尺寸不符合規則");
    }

    public static DriverPhotoFailure tooLarge() {
        return new DriverPhotoFailure("PHOTO_TOO_LARGE", 422, "每張照片不可超過5MiB");
    }

    public static DriverPhotoFailure unavailable() {
        return new DriverPhotoFailure("PHOTO_STORAGE_UNAVAILABLE", 503, "尚無已核准的私有照片儲存服務");
    }

    public static DriverPhotoFailure integrity() {
        return new DriverPhotoFailure("PHOTO_INTEGRITY_FAILURE", 409, "照片物件與原始證據不一致");
    }

    public static DriverPhotoFailure intentConflict() {
        return new DriverPhotoFailure("PHOTO_INTENT_CONFLICT", 409, "原上傳識別已綁定不同內容或範圍");
    }
}
