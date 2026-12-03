package com.xksystem.logistics.tms.driver.photo;

import com.xksystem.logistics.tms.PolicyMode;
import java.util.List;

/** Unregistered fail-closed provider. No environment/property/ADM activation switch. */
public final class UnavailableDriverPhotoStorage implements DriverPhotoStorage {
    @Override public PolicyMode mode() { return PolicyMode.UNCONFIRMED; }
    @Override public ObjectRef putOnce(Intent intent, DriverPhotoContent content) { throw DriverPhotoFailure.unavailable(); }
    @Override public byte[] read(ObjectRef object) { throw DriverPhotoFailure.unavailable(); }
    @Override public List<StagedObject> inspect() { throw DriverPhotoFailure.unavailable(); }
    @Override public void quarantine(ObjectRef object, String reason) { throw DriverPhotoFailure.unavailable(); }
}
