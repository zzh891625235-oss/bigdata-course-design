package com.zhitu.service;

import java.util.Map;

public interface ResumeService {
    Map<String, Object> generateResume(Long userId);
    Map<String, Object> getResume(Long userId);

    /**
     * 保存在线编辑后的简历。
     * 只接受白名单字段并做长度清洗，避免把任意结构写进 content JSON。
     */
    Map<String, Object> saveResume(Long userId, Map<String, Object> resume);

    /** 获取简历历史版本元信息列表（按创建时间倒序） */
    java.util.List<Map<String, Object>> getResumeVersions(Long userId);

    /** 按版本号获取指定简历版本正文（含总结与五类记录统计） */
    Map<String, Object> getResumeVersion(Long userId, Integer version);
}
