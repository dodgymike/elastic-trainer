import type { Activity, UploadedResult } from "../api/types";

/** The result's activity; a missing value is training (contract section 4). */
export function activityOf(r: UploadedResult): Activity {
  return r.activity === "post_run" ? "post_run" : "training";
}

export function filterByActivity(results: readonly UploadedResult[], activity: Activity): UploadedResult[] {
  return results.filter((r) => activityOf(r) === activity);
}

/** Splits results into training and after-run, keeping the input order. */
export function splitByActivity(results: readonly UploadedResult[]): {
  training: UploadedResult[];
  postRun: UploadedResult[];
} {
  const training: UploadedResult[] = [];
  const postRun: UploadedResult[] = [];
  for (const r of results) (activityOf(r) === "post_run" ? postRun : training).push(r);
  return { training, postRun };
}
