package kz.insar.blogplatform.api;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Response of GET /posts/{id}/comments.
 */
@Data
@Builder(toBuilder = true)
@AllArgsConstructor
@NoArgsConstructor
public class CommentPageDTO {
    private List<CommentDTO> comments;
    @JsonProperty("next_cursor")
    private String nextCursor;

}
