package com.xksystem.logistics.tms.driver;

import com.xksystem.logistics.tom.TaskQueries;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Independent engineering DTOs. These never replace a v1 response or grant a production route. */
public final class DriverExecutionDtos {
    private DriverExecutionDtos() {}
    public enum Action { ACK, DEPART, PROGRESS, ARRIVE, SUBMIT, UPLOAD_PHOTO, REPORT_EXCEPTION, SUPPLEMENT }
    public enum Purpose { DEPARTURE, ARRIVAL, EXCEPTION }
    public enum Phase { WAITING, DEPARTED, IN_PROGRESS, AWAITING_COMPLETION }
    public record Execution(Phase phase,long version,Instant acceptedAt,Instant departedAt,
                            Instant submittedAt,String submissionStatus) {}
    public record Task(UUID assignmentId,UUID taskId,String taskNo,String taskKind,String pickupName,
                       String deliveryName,long generation,Execution execution) {}
    public record Policy(boolean enabled,boolean canReadPhotos,String blocker,long maxBytes,int maxSide,
                         int maxPhotosPerMilestone,List<String> allowedContentTypes) {
        public Policy { allowedContentTypes=List.copyOf(allowedContentTypes); }
    }
    public record Photo(UUID id,UUID assignmentId,UUID taskId,long generation,long executionVersion,Purpose purpose,
                        String contentType,long byteSize,int width,int height,String sha256,Instant verifiedAt,
                        UUID exceptionId,UUID requestId,Long caseVersion) {}
    public record Event(UUID id,Action action,Phase fromPhase,Phase toPhase,long fromVersion,long toVersion,
                        Instant occurredAt,List<UUID> photoIds,UUID exceptionId) {
        public Event { photoIds=List.copyOf(photoIds); }
    }
    public record SupplementRequest(UUID id,long caseVersion,String reason,Instant requestedAt) {}
    public record ExceptionEvent(UUID id,String action,long fromVersion,long toVersion,String reason,
                                 Instant occurredAt,UUID requestId,List<UUID> photoIds) {
        public ExceptionEvent { photoIds=List.copyOf(photoIds); }
    }
    public record ExceptionCase(UUID id,UUID assignmentId,long generation,long reportedExecutionVersion,
                                String reason,Instant reportedAt,String status,long version,
                                SupplementRequest activeRequest,List<ExceptionEvent> history) {
        public ExceptionCase { history=List.copyOf(history); }
    }
    public record Submission(UUID id,Instant submittedAt,long executionVersion,String status) {}
    public record Detail(Task task,String pickupAddress,String deliveryAddress,TaskQueries.Contact siteContact,
                         String plannedStartAt,String plannedEndAt,String mainVehiclePlate,String trailerPlate,
                         Policy policy,List<Photo> photos,List<ExceptionCase> exceptions,List<Event> history) {
        public Detail { photos=List.copyOf(photos);exceptions=List.copyOf(exceptions);history=List.copyOf(history); }
    }
    public record Result(UUID assignmentId,UUID taskId,long generation,Execution execution,Event event,
                         Photo photo,ExceptionCase exception,Submission submission) {}
    public record ReadPhoto(Photo metadata,byte[] bytes) {
        public ReadPhoto { bytes=bytes.clone(); }
        @Override public byte[] bytes(){return bytes.clone();}
    }
    public record Orphan(UUID objectId,String sha256,String disposition) {}
}
