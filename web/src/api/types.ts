// Wire types for the website's reads (contract docs/backend-api.md sections 4 and 5b).

export type Activity = "training" | "post_run";

/** One timed item in a result: exactly EXERCISE_UPLOAD_FIELDS. */
export interface ExerciseResult {
  exerciseId: string;
  setsCompleted: number;
  repsCompleted: number;
  workSeconds: number;
  skipped: boolean;
}

/** One uploaded result: exactly the upload fields. A missing `activity` means training. */
export interface UploadedResult {
  resultId: string;
  sessionId: string;
  programmeId: string;
  startedAtEpochMs: number;
  finishedAtEpochMs: number;
  activeSeconds: number;
  completed: boolean;
  activity?: Activity;
  exercises: ExerciseResult[];
}

/** One programme in GET /v1/web/progress; `daysDone` are 0-based day indexes. */
export interface ProgrammeProgress {
  programmeId: string;
  daysDone: number[];
  updatedAtEpochMs: number;
}
