package com.accoffice.library.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Map;

@Component
public class BankDirectory {
    public final Map<String, String> names;

    public BankDirectory(ObjectMapper mapper) throws IOException {
        try (var stream = new ClassPathResource("library-banks.json").getInputStream()) {
            names = mapper.readValue(stream, new TypeReference<>() {});
        }
    }
}
