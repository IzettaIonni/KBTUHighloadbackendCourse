package kz.insar.blogplatform.async;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LikeBatchHandlerTest {

    @Test
    void testCountPerPost_ShouldAggregateAndSortByPostId() {
        var delta = LikeBatchHandler.countPerPost(List.of(7L, 3L, 7L, 1L, 7L, 3L));

        assertEquals(Map.of(1L, 1L, 3L, 2L, 7L, 3L), delta);
        // ascending ids: every transaction locks the post rows in the same order
        assertEquals(List.of(1L, 3L, 7L), new ArrayList<>(delta.keySet()));
    }
}
