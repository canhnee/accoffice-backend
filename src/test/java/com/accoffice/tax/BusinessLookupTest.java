package com.accoffice.tax;

import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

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
}
