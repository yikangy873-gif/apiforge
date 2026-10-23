package com.lingye.server.contract;

/**
 * 调用日志查询参数，按 HTTP 查询参数原样传入（未传为 null），由 {@link CallLogQueries} 校验。
 * httpStatus、channel、requestId、errorId、lookup（requestId 或 errorId）与游标 before 在日志库模式下走索引；
 * 文件模式同样支持前五项筛选，忽略 before。
 */
public record CallLogSearch(String appId, String endpointId, String outcome, String appKeyword, String endpointKeyword,
                            String payloadKeyword, String requestKeyword, String responseKeyword, String startTime, String endTime,
                            String httpStatus, String channel, String requestId, String errorId, String lookup, String before,
                            String limit, String offset) {
    static CallLogSearch of(String appId, String endpointId, String outcome, String appKeyword, String endpointKeyword,
                            String payloadKeyword, String requestKeyword, String responseKeyword, String startTime, String endTime,
                            String limit, String offset) {
        return new CallLogSearch(appId, endpointId, outcome, appKeyword, endpointKeyword, payloadKeyword, requestKeyword, responseKeyword,
                startTime, endTime, null, null, null, null, null, null, limit, offset);
    }
}
