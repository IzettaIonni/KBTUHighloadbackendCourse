package kz.insar.blogplatform.services;

import kz.insar.blogplatform.repositories.entities.CommentEntity;

/**
 * What createComment does to comment_count of the post, inside the request transaction:
 * add one directly (SIS #2/#3), or write an event to the outbox that a Kafka consumer counts later (SIS #4).
 */
public interface CommentCounter {

    void commentAdded(CommentEntity comment);
}
