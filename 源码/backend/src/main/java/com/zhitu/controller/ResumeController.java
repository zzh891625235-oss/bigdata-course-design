package com.zhitu.controller;

import com.zhitu.dto.Result;
import com.zhitu.service.ResumeService;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api")
public class ResumeController {

    private final ResumeService resumeService;

    public ResumeController(ResumeService resumeService) {
        this.resumeService = resumeService;
    }

    @PostMapping("/ai/generate-resume")
    public Result<Map<String, Object>> generate(Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        return Result.success("简历生成成功", resumeService.generateResume(userId));
    }

    /** 获取简历（未生成时返回 200 + null，避免前端弹红色错误提示） */
    @GetMapping("/resume")
    public Result<Map<String, Object>> getResume(Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        Map<String, Object> resume = resumeService.getResume(userId);
        if (resume == null) return Result.success("尚未生成简历", null);
        return Result.success(resume);
    }

    /** 在线编辑后保存：先生成一份简历，再按自己的经历修改，修改会持久化 */
    @PutMapping("/resume")
    public Result<Map<String, Object>> saveResume(@RequestBody Map<String, Object> body, Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        return Result.success("简历已保存", resumeService.saveResume(userId, body));
    }

    /** 简历 / 成长档案历史版本列表（MongoDB 全量保留） */
    @GetMapping("/resume/versions")
    public Result<java.util.List<java.util.Map<String, Object>>> versions(Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        return Result.success(resumeService.getResumeVersions(userId));
    }

    /** 按版本号查看历史简历内容 */
    @GetMapping("/resume/versions/{version}")
    public Result<Map<String, Object>> version(@PathVariable Integer version, Authentication auth) {
        Long userId = (Long) auth.getPrincipal();
        Map<String, Object> r = resumeService.getResumeVersion(userId, version);
        return r == null ? Result.success("该版本不存在", null) : Result.success(r);
    }
}
