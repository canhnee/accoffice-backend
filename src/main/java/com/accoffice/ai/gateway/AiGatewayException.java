package com.accoffice.ai.gateway;

public class AiGatewayException extends RuntimeException {
    public enum Kind { NOT_CONFIGURED, AUTHENTICATION, QUOTA, MODEL_UNAVAILABLE, TIMEOUT, RATE_LIMIT, PROVIDER, INVALID_RESPONSE }
    private final Kind kind;
    private final int status;

    public AiGatewayException(Kind kind, int status, String safeMessage) {
        super(safeMessage);
        this.kind = kind;
        this.status = status;
    }
    public AiGatewayException(Kind kind, String safeMessage, Throwable cause) {
        super(safeMessage, cause);
        this.kind = kind;
        this.status = 0;
    }
    public Kind getKind() { return kind; }
    public int getStatus() { return status; }
}
