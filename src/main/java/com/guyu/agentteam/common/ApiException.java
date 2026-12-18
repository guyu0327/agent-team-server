package com.guyu.agentteam.common;

public class ApiException extends RuntimeException {

    private final int status;

    public ApiException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int getStatus() {
        return status;
    }

    public static ApiException badRequest(String message) {
        return new ApiException(400, message);
    }

    public static ApiException notFound(String message) {
        return new ApiException(404, message);
    }

    /** 上游第三方服务调用失败（网络不可达 / 非法响应），消息短、详情进日志 */
    public static ApiException upstream(String message) {
        return new ApiException(502, message);
    }
}
