package scholarchain.services.api.jobs

import scholarchain.services.api.*
import scholarchain.services.api.query.QueryViews

/**
 * The Jobs API's application logic.
 *
 *   - [[status]]: the job's state, stage, timestamps, error, and links.
 *   - [[result]]: a SUCCEEDED job's answer. When the workflow produced an answer over an evidence
 *     bundle, the answer is read back from the EvidenceBundle table (through the guard, dependency
 *     `evidence-bundle-store`), so the result is the stored, audited answer; if the stored item has
 *     no answer (the audit write failed, which the response's `audit` reports), the workflow's
 *     answer is returned. An abstention without a bundle has nothing stored to read. QUEUED and
 *     RUNNING jobs are 409 JOB_NOT_FINISHED; FAILED jobs are 409 JOB_FAILED with the job's error
 *     code in `details`.
 *
 * Jobs are read from the shared job registry, so every task answers for every job. A job that is
 * overdue (not terminal at its deadline, for example because the task running it stopped) is
 * expired to FAILED with TIMEOUT on read. A job ID that is malformed, unknown, or no longer
 * retained is 404 JOB_NOT_FOUND; a registry failure is the registry's typed error (504, 503, or
 * 502).
 */
final class JobService(
    jobs: RegistryJobs,
    answers: StoredAnswers,
    guard: DownstreamGuard,
    maxJobIdChars: Int
) {
  import JobService.*

  private def find(jobId: String): Either[ApiError, JobRecord] =
    if (jobId.length > maxJobIdChars || !JobId.matches(jobId)) Left(NotFound)
    else
      jobs.current(jobId) match {
        case Left(f)        => Left(jobs.apiError(f))
        case Right(None)    => Left(NotFound)
        case Right(Some(j)) => Right(j)
      }

  def status(jobId: String): Either[ApiError, JobStatusView] = find(jobId).map(QueryViews.status)

  def result(jobId: String): Either[ApiError, QueryResponse] =
    find(jobId).flatMap { j =>
      (j.state, j.outcome) match {
        case (JobState.Succeeded, Some(o)) =>
          o.answer match {
            case None => Right(QueryViews.response(j, o, None))
            case Some(a) =>
              guard
                .call(AnswerDependency)(
                  answers
                    .find(a.queryId, a.evidenceBundleId)
                    .left
                    .map(DownstreamFailure.ofStorage(AnswerDependency, _))
                )
                .left
                .map(f => f.toApiError.copy(jobId = Some(j.jobId)))
                .map(stored => QueryViews.response(j, o, Some(stored.getOrElse(a))))
          }
        case (JobState.Failed, _) =>
          Left(
            ApiError(
              ErrorCode.JobFailed,
              "the job failed and has no result",
              j.error.toVector.map(e => FieldIssue("job.error.code", e.code.wire)),
              jobId = Some(j.jobId),
              // a job refused by an open circuit tells the client when resubmitting can work
              retryAfterSeconds = j.error.flatMap(_.retryAfterSeconds)
            )
          )
        case (s, _) =>
          Left(
            ApiError(
              ErrorCode.JobNotFinished,
              "the job has not finished",
              Vector(FieldIssue("job.state", s.wire)),
              jobId = Some(j.jobId)
            )
          )
      }
    }
}

object JobService {
  val AnswerDependency = "evidence-bundle-store"
  private val JobId = "[A-Za-z0-9][A-Za-z0-9._:-]*".r
  private val NotFound = ApiError(ErrorCode.JobNotFound, "no job has this ID")
}
