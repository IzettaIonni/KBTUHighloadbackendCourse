package kz.insar.blogplatform.services.impl;

import kz.insar.blogplatform.common.CurrentInstantSupplier;
import kz.insar.blogplatform.common.RequestHasher;
import kz.insar.blogplatform.converters.EntityConverter;
import kz.insar.blogplatform.domain.*;
import kz.insar.blogplatform.domain.exceptions.InvalidDataException;
import kz.insar.blogplatform.domain.exceptions.ObjectNotFoundException;
import kz.insar.blogplatform.repositories.CommentRepository;
import kz.insar.blogplatform.repositories.LikeRepository;
import kz.insar.blogplatform.repositories.PostRepository;
import kz.insar.blogplatform.repositories.entities.CommentEntity;
import kz.insar.blogplatform.repositories.entities.PostEntity;
import kz.insar.blogplatform.services.CommentCounter;
import kz.insar.blogplatform.services.IdempotencyService;
import kz.insar.blogplatform.services.PostService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.function.Supplier;

@Service
public class PostServiceImpl implements PostService {

    public static final int MAX_TEXT_LENGTH = 5000;

    private final PostRepository postRepository;

    private final CommentRepository commentRepository;

    private final LikeRepository likeRepository;

    private final IdempotencyService idempotencyService;

    private final EntityConverter converter;

    private final Supplier<Instant> currentTime;

    private final CommentCounter commentCounter;

    public PostServiceImpl(PostRepository postRepository, CommentRepository commentRepository,
                           LikeRepository likeRepository, IdempotencyService idempotencyService,
                           EntityConverter converter, Supplier<Instant> currentTime, CommentCounter commentCounter) {
        if (postRepository == null || commentRepository == null || likeRepository == null
                || idempotencyService == null || converter == null
                || currentTime == null || commentCounter == null) {
            throw new NullPointerException();
        }
        this.postRepository = postRepository;
        this.commentRepository = commentRepository;
        this.likeRepository = likeRepository;
        this.idempotencyService = idempotencyService;
        this.converter = converter;
        this.currentTime = currentTime;
        this.commentCounter = commentCounter;
    }

    public PostServiceImpl(PostRepository postRepository, CommentRepository commentRepository,
                           LikeRepository likeRepository, IdempotencyService idempotencyService,
                           EntityConverter converter, Supplier<Instant> currentTime) {
        this(postRepository, commentRepository, likeRepository, idempotencyService, converter, currentTime,
                new DirectCommentCounter(postRepository));
    }

    public PostServiceImpl(PostRepository postRepository, CommentRepository commentRepository,
                           LikeRepository likeRepository, IdempotencyService idempotencyService) {
        this(postRepository, commentRepository, likeRepository, idempotencyService,
                new EntityConverter(), new CurrentInstantSupplier());
    }

    /**
     * commentCounter: {@link DirectCommentCounter}, or the outbox of SIS #4 ({@code blog.kafka.comments=outbox}).
     */
    @Autowired
    public PostServiceImpl(PostRepository postRepository, CommentRepository commentRepository,
                           LikeRepository likeRepository, IdempotencyService idempotencyService,
                           CommentCounter commentCounter) {
        this(postRepository, commentRepository, likeRepository, idempotencyService,
                new EntityConverter(), new CurrentInstantSupplier(), commentCounter);
    }

    /*
     * Transactions (profile "pg"; in memory there is no transaction manager and the annotations do nothing):
     * - writes run in one read-write transaction on the primary: idempotency key + row + counter + saved response
     *   are committed together, a failure rolls all of them back;
     * - reads run in a read-only transaction; with a replica configured, PgConfig sends read-only
     *   transactions to the replica, so this annotation is what routes reads.
     */

    @Override
    @Transactional
    public Post createPost(PostCreate request, @Nullable String idempotencyKey) {
        validateText(request.getText());
        var hash = RequestHasher.hash("createPost", request.getText());

        // the saved response is the entity: a plain bean that can be stored as JSON and read back
        var entity = idempotencyService.execute(request.getAuthor(), idempotencyKey, hash, PostEntity.class,
                () -> postRepository.save(converter.fromDomain(request, currentTime.get())));
        return converter.toDomain(entity);
    }

    @Override
    @Transactional(readOnly = true)
    public Post getPost(PostId id) {
        return converter.toDomain(findPost(id));
    }

    @Override
    @Transactional(readOnly = true)
    public PostPage listPosts(PostPageParams params) {
        int limit = checkLimit(params.getLimit());

        // one extra row tells whether a next page exists
        var entities = postRepository.findPage(params.getCursor(), limit + 1);
        var posts = entities.stream().limit(limit).map(converter::toDomain).toList();

        PostCursor nextCursor = null;
        if (entities.size() > limit) {
            nextCursor = PostCursor.of(posts.get(posts.size() - 1));
        }
        return PostPage.builder()
                .posts(posts)
                .nextCursor(nextCursor)
                .build();
    }

    @Override
    @Transactional
    public Comment createComment(CommentCreate request, @Nullable String idempotencyKey) {
        validateText(request.getText());
        var hash = RequestHasher.hash("createComment", request.getPostId().getId(), request.getText());

        var entity = idempotencyService.execute(request.getAuthor(), idempotencyKey, hash, CommentEntity.class, () -> {
            var postId = request.getPostId();
            findPost(postId);
            var comment = commentRepository.save(converter.fromDomain(request, currentTime.get()));
            commentCounter.commentAdded(comment);
            return comment;
        });
        return converter.toDomain(entity);
    }

    @Override
    @Transactional(readOnly = true)
    public CommentPage listComments(PostId postId, CommentPageParams params) {
        int limit = checkLimit(params.getLimit());
        findPost(postId);

        // one extra row tells whether a next page exists
        var entities = commentRepository.findPage(postId.getId(), params.getCursor(), limit + 1);
        var comments = entities.stream().limit(limit).map(converter::toDomain).toList();

        CommentCursor nextCursor = null;
        if (entities.size() > limit) {
            nextCursor = CommentCursor.of(comments.get(comments.size() - 1));
        }
        return CommentPage.builder()
                .comments(comments)
                .nextCursor(nextCursor)
                .build();
    }

    @Override
    @Transactional
    public Post likePost(PostId id, UserId user) {
        var post = findPost(id);
        if (likeRepository.save(id, user)) {
            post = postRepository.incrementLikeCount(id.getId()).orElseThrow(() -> notFound(id));
        }
        return converter.toDomain(post);
    }

    private PostEntity findPost(PostId id) {
        return postRepository.findById(id).orElseThrow(() -> notFound(id));
    }

    private static ObjectNotFoundException notFound(PostId id) {
        return new ObjectNotFoundException("post is not found: " + id);
    }

    private static int checkLimit(int limit) {
        if (limit < 1) {
            throw new InvalidDataException("limit must be positive");
        }
        return Math.min(limit, PostPageParams.MAX_LIMIT);
    }

    private static void validateText(@Nullable String text) {
        if (text == null || text.isBlank()) {
            throw new InvalidDataException("text must not be blank");
        }
        if (text.length() > MAX_TEXT_LENGTH) {
            throw new InvalidDataException("text is longer than " + MAX_TEXT_LENGTH);
        }
    }
}
