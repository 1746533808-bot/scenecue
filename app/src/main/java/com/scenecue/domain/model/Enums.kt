package com.scenecue.domain.model

enum class ProjectStatus { DRAFT, ACTIVE, REVIEWING, COMPLETED, ARCHIVED }

enum class ShotMediaType { VIDEO, PHOTO }

enum class ShotType {
    WIDE, MEDIUM, CLOSE_UP, EXTREME_CLOSE_UP, DETAIL,
    TWO_SHOT, OVER_THE_SHOULDER, POV, OTHER
}

enum class ShotAngle { EYE_LEVEL, HIGH_ANGLE, LOW_ANGLE, OVERHEAD, OTHER }

enum class SubjectKind { PERSON, OBJECT, GROUP, PLACE, OTHER }

enum class TakeStatus { PENDING_REVIEW, ACCEPTED, REJECTED, NEEDS_RETAKE }

enum class ShotOverrideStatus { SKIPPED }

enum class CoverageStatus {
    NOT_STARTED,
    IN_PROGRESS,
    PENDING_REVIEW,
    COVERED,
    NEEDS_RETAKE,
    SKIPPED,
    OPTIONAL_UNCOVERED
}

enum class CameraMode { AR_3D, CAMERA_2D, IMPORTED }

enum class TrackingStatus { TRACKING, PAUSED, STOPPED, LOST, UNKNOWN }

enum class DirectorPhase {
    PLANNING, SCOUTING, POSITIONING, READY_TO_CAPTURE,
    CAPTURING, REVIEWING, SHOT_COMPLETED, NEXT_SHOT,
    PROJECT_REVIEW, COMPLETED, PAUSED
}

enum class RuntimeMode { AR_3D, CAMERA_2D, MANUAL }
