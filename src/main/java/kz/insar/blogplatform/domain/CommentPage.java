package kz.insar.blogplatform.domain;

import lombok.Builder;
import lombok.Data;
import lombok.NonNull;
import org.springframework.lang.Nullable;

import java.util.List;

@Data
@Builder(toBuilder = true)
public class CommentPage {
    @NonNull
    private final List<Comment> comments;
    @Nullable
    private final CommentCursor nextCursor;

}
