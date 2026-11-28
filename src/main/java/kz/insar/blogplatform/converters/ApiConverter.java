package kz.insar.blogplatform.converters;

import kz.insar.blogplatform.api.CommentDTO;
import kz.insar.blogplatform.api.CommentPageDTO;
import kz.insar.blogplatform.api.PostDTO;
import kz.insar.blogplatform.api.PostPageDTO;
import kz.insar.blogplatform.domain.*;
import kz.insar.blogplatform.domain.exceptions.InvalidDataException;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

@Service
public class ApiConverter {

    public PostDTO toApi(Post post) {
        return PostDTO.builder()
                .id(post.getId().getId())
                .author(post.getAuthor().getId())
                .text(post.getText())
                .createdAt(post.getCreatedAt())
                .likeCount(post.getLikeCount())
                .commentCount(post.getCommentCount())
                .build();
    }

    public CommentDTO toApi(Comment comment) {
        return CommentDTO.builder()
                .id(comment.getId().getId())
                .postId(comment.getPostId().getId())
                .author(comment.getAuthor().getId())
                .text(comment.getText())
                .createdAt(comment.getCreatedAt())
                .build();
    }

    public PostPageDTO toApi(PostPage page) {
        return PostPageDTO.builder()
                .posts(page.getPosts().stream().map(this::toApi).toList())
                .nextCursor(toApiCursor(page.getNextCursor()))
                .build();
    }

    public CommentPageDTO toApi(CommentPage page) {
        return CommentPageDTO.builder()
                .comments(page.getComments().stream().map(this::toApi).toList())
                .nextCursor(toApiCommentCursor(page.getNextCursor()))
                .build();
    }

    /**
     * Cursor is base64url("createdAtMillis:postId").
     */
    @Nullable
    public String toApiCursor(@Nullable PostCursor cursor) {
        if (cursor == null) {
            return null;
        }
        return encodeCursor(cursor.getCreatedAt(), cursor.getId().getId());
    }

    @Nullable
    public PostCursor toDomainCursor(@Nullable String cursor) {
        var raw = decodeCursor(cursor);
        if (raw == null) {
            return null;
        }
        return PostCursor.builder()
                .createdAt(raw.createdAt())
                .id(PostId.of(raw.id()))
                .build();
    }

    /**
     * Same format as the feed cursor: base64url("createdAtMillis:commentId").
     */
    @Nullable
    public String toApiCommentCursor(@Nullable CommentCursor cursor) {
        if (cursor == null) {
            return null;
        }
        return encodeCursor(cursor.getCreatedAt(), cursor.getId().getId());
    }

    @Nullable
    public CommentCursor toDomainCommentCursor(@Nullable String cursor) {
        var raw = decodeCursor(cursor);
        if (raw == null) {
            return null;
        }
        return CommentCursor.builder()
                .createdAt(raw.createdAt())
                .id(CommentId.of(raw.id()))
                .build();
    }

    public PostPageParams toDomainPageParams(@Nullable String cursor, @Nullable Integer limit) {
        return PostPageParams.builder()
                .cursor(toDomainCursor(cursor))
                .limit(limit == null ? PostPageParams.DEFAULT_LIMIT : limit)
                .build();
    }

    public CommentPageParams toDomainCommentPageParams(@Nullable String cursor, @Nullable Integer limit) {
        return CommentPageParams.builder()
                .cursor(toDomainCommentCursor(cursor))
                .limit(limit == null ? PostPageParams.DEFAULT_LIMIT : limit)
                .build();
    }

    private record RawCursor(Instant createdAt, long id) {
    }

    private static String encodeCursor(Instant createdAt, long id) {
        var raw = createdAt.toEpochMilli() + ":" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    @Nullable
    private static RawCursor decodeCursor(@Nullable String cursor) {
        if (cursor == null || cursor.isEmpty()) {
            return null;
        }
        try {
            var raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            var parts = raw.split(":");
            if (parts.length != 2) {
                throw new InvalidDataException("malformed cursor");
            }
            return new RawCursor(Instant.ofEpochMilli(Long.parseLong(parts[0])), Long.parseLong(parts[1]));
        } catch (IllegalArgumentException e) {
            throw new InvalidDataException("malformed cursor", e);
        }
    }

    public UserId toDomainUser(@Nullable String user) {
        if (user == null || user.isBlank()) {
            throw new InvalidDataException("user id is missing");
        }
        return UserId.of(user);
    }
}
