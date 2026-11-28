package kz.insar.blogplatform.domain;

import lombok.Builder;
import lombok.Data;
import org.springframework.lang.Nullable;

/**
 * Comments of a post, oldest first. Same limits as the feed.
 */
@Data
@Builder(toBuilder = true)
public class CommentPageParams {
    @Nullable
    private final CommentCursor cursor;
    private final int limit;

}
