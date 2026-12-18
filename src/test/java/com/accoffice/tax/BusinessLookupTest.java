package com.accoffice.tax;

import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BusinessLookupTest {
    private final BusinessLookup service = new BusinessLookup(new ObjectMapper());

    @Test
    void distinguishesMissingFieldsFromMismatchAndProviderErrors() throws Exception {
        String mst = "0000000001";
        byte[] body = """
            {"code":"00","data":{"id":"0000000001","name":"Demo","address":null}}
            """.getBytes();
        assertEquals("", service.decode(mst, 200, body).address());
        assertEquals(ErrorCode.EXTERNAL_ERROR, assertThrows(BusinessException.class,
                () -> service.decode("0000000002", 200, body)).getErrorCode());
        assertEquals(ErrorCode.TOO_MANY_REQUESTS, assertThrows(BusinessException.class,
                () -> service.decode(mst, 429, body)).getErrorCode());
        assertEquals(ErrorCode.NOT_FOUND, assertThrows(BusinessException.class,
                () -> service.decode(mst, 200, "{\"code\":\"51\"}".getBytes())).getErrorCode());
    }

    @Test
    void batchDeduplicatesAndReportsInvalidEntriesPerItem() {
        var res = service.lookupBatch("organization", List.of("invalid", "invalid", "abc"), null);
        assertEquals("organization", res.kind());
        assertEquals(2, res.total());
        assertEquals(0, res.found());
        assertEquals(2, res.errors());
    }

    @Test
    void personalLookupReturnsUnconfiguredStatusWhenNoProviderUrl() {
        var res = service.lookupPersonal("012345678912", "Nguyen Van A", "Ha Noi", null);
        assertFalse(res.found());
        assertFalse(res.configured());
        assertEquals("unconfigured", res.source());
    }
}
