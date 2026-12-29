package com.foggyframework.dataset.client.domain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PagingRequestTest {
    @Test void offsetsUseOneBasedPagesAndAllowPartialPages() {
        var request = new PagingRequest<>();
        request.setPageSize(3);
        for (int start : new int[]{0, 1, 3, 6, 7}) {
            request.setStart(start);
            assertEquals(start / 3 + 1, request.getPage(), "offset " + start);
        }
    }

    @Test void explicitOffsetAndLimitOverrideFactoryPageDefaults() {
        var request = PagingRequest.buildPagingRequest("test", 10);
        request.setStart(7);
        request.setLimit(3);
        assertEquals(3, request.getPage());
        request.setLimit(0);
        assertEquals(1, request.getPage());
    }

    @Test void pageAndSizeStillResolveWhenNoOffsetIsSupplied() {
        var request = new PagingRequest<>();
        request.setPage(4);
        request.setPageSize(5);
        request.resolveForQuery(10);
        assertEquals(15, request.getStart());
        assertEquals(4, request.getPage());
    }
}
