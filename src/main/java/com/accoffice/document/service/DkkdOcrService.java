package com.accoffice.document.service;

import com.accoffice.ai.ocr.AiOcrService;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

/** Compatibility mapper for DOC; all transport and model work is delegated to the shared AI Core. */
@Service
public class DkkdOcrService {
    private final AiOcrService aiOcr;

    public record DkkdData(String mst, String companyName, String address, String representative,
                           String position, String idNumber, String issueDate, String issuePlace,
                           String phone, String email, String dateOfBirth, String permanentAddress) {}

    public DkkdOcrService(AiOcrService aiOcr) { this.aiOcr = aiOcr; }

    public DkkdData extract(List<MultipartFile> files, boolean consent, long userId, UUID requestId) throws IOException {
        var fields = aiOcr.extract(files, AiOcrService.BUSINESS_LICENSE, consent, userId, requestId).fields();
        return new DkkdData(fields.get("mst"), fields.get("companyName"), fields.get("address"),
                fields.get("representative"), fields.get("position"), fields.get("idNumber"),
                fields.get("issueDate"), fields.get("issuePlace"), fields.get("phone"),
                fields.get("email"), fields.get("dateOfBirth"), fields.get("permanentAddress"));
    }
}
