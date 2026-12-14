package io.uqp.workspace.domain.governance;

import java.util.List;

/**
 * Enterprise integration point. Install one thread-safe implementation via Java ServiceLoader.
 * Use service credentials from the deployment, never a user's token. Do not log content.
 */
public interface GitReviewAdapter
{
    record Review(String commitSha, long number, String url) {}

    /** state is REVIEWING, CLOSED, or MERGED. Only MERGED carries an approved reviewer and merge commit. */
    record Decision(String state, String mergeSha, String reviewer) {}

    /**
     * Commit the exact UTF-8 file to branch, push, then request review against targetBranch and
     * notify the supplied accounts. Reuse the same commit and review for retries of project + branch.
     * Reject an existing branch whose content differs. Never push directly to the tracked ref.
     */
    Review submit(String project, String targetBranch, String branch, String path, String content,
            String title, List<String> reviewerIds, String requester);

    /**
     * Verify repository, refs, commit, independent approval, and the exact merged file bytes.
     * Return MERGED only after checking all of these against the enterprise Git service.
     * A timeout is an unknown result. Throw rather than treating it as success or rejection.
     */
    Decision inspect(String project, String targetBranch, String branch, String path, String content,
            Review review, List<String> reviewerIds, String requester);
}
