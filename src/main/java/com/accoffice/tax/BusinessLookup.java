package com.accoffice.tax;

import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

@Service
@RequiredArgsConstructor
public class BusinessLookup {
    private final ObjectMapper json;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();

    public record Result(String mst, String name, String address, String status,
                         String shortName, String internationalName, String disclaimer) {}

    public Result lookup(String mst) {
        if (!mst.matches("[0-9]{10}(-[0-9]{3})?")) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, "Nhập 10 chữ số hoặc 10 chữ số kèm -xxx.");
        }
        var request = HttpRequest.newBuilder(URI.create("https://api.vietqr.io/v2/business/" + mst))
                .timeout(Duration.ofSeconds(8)).header("Accept", "application/json").GET().build();
        try {
            var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            return decode(mst, response.statusCode(), response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException e) {
            throw unavailable();
        }
    }

    Result decode(String mst, int status, byte[] body) throws IOException {
        if (status == 429) throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, "VietQR quá tải. Vui lòng thử lại sau.");
        if (status != 200) throw unavailable();
        JsonNode root = json.readTree(body);
        String code = root.path("code").asText();
        if ("51".equals(code)) throw new BusinessException(ErrorCode.NOT_FOUND, "VietQR chưa có kết quả cho mã này.");
        JsonNode data = root.path("data");
        if (!"00".equals(code) || !mst.equals(data.path("id").asText()) || data.path("name").asText("").isBlank()) {
            throw unavailable();
        }
        return new Result(mst, data.path("name").asText(), data.path("address").asText(""),
                data.path("status").asText(""), data.path("shortName").asText(""),
                data.path("internationalName").asText(""), root.at("/metadata/disclaimer").asText(""));
    }

    private BusinessException unavailable() {
        return new BusinessException(ErrorCode.EXTERNAL_ERROR, "Không đọc được dữ liệu VietQR. Vui lòng thử lại.");
    }
}
