package top.aole.vend.modules.cofix;

/**
 * 共修桥接专用异常：保留精确 HTTP 状态码与业务错误码，供 CofixBridgeController 直出标准 JSON 错误体。
 */
public class CofixBridgeException extends RuntimeException {
    private final int status;
    private final String code;

    public CofixBridgeException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }
}
