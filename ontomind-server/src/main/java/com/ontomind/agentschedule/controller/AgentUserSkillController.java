package com.ontomind.agentschedule.controller;

import com.ontomind.agentschedule.model.AgentUserSkill;
import com.ontomind.agentschedule.service.AgentUserSkillService;
import com.ontomind.common.response.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@RestController
@RequestMapping("/api/v1/agent-skills")
@RequiredArgsConstructor
@Tag(name = "Agent用户技能管理", description = "本体智能体\"我的技能\"持久化存储")
public class AgentUserSkillController {

    private final AgentUserSkillService skillService;

    @GetMapping
    @Operation(summary = "列出用户技能", description = "获取当前用户的所有技能")
    public Result<List<Map<String, Object>>> listSkills() {
        String username = getCurrentUsername();
        List<AgentUserSkill> skills = skillService.listSkills(username);
        List<Map<String, Object>> result = skills.stream()
                .map(this::toSkillMap)
                .collect(Collectors.toList());
        return Result.success(result);
    }

    @PostMapping
    @Operation(summary = "添加技能", description = "添加技能到\"我的技能\"列表，已存在则忽略")
    public Result<Map<String, Object>> addSkill(@RequestBody Map<String, Object> body) {
        String username = getCurrentUsername();
        AgentUserSkill skill = skillService.addSkill(username, body);
        return Result.success(toSkillMap(skill));
    }

    @DeleteMapping("/by-name/{skillName}")
    @Operation(summary = "移除技能", description = "从\"我的技能\"列表中移除指定技能")
    public Result<Void> removeSkill(@PathVariable String skillName) {
        String username = getCurrentUsername();
        skillService.removeSkill(username, skillName);
        return Result.success();
    }

    private String getCurrentUsername() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null) {
            return auth.getName();
        }
        return "anonymous";
    }

    private Map<String, Object> toSkillMap(AgentUserSkill s) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", s.getId());
        map.put("skillName", s.getSkillName());
        map.put("description", s.getDescription());
        map.put("tag", s.getTag());
        map.put("prompt", s.getPrompt());
        map.put("createdAt", s.getCreatedAt() != null ? s.getCreatedAt().toString() : null);
        return map;
    }
}
