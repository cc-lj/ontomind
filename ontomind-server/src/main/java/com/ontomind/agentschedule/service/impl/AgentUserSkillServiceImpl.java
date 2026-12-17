package com.ontomind.agentschedule.service.impl;

import com.ontomind.agentschedule.model.AgentUserSkill;
import com.ontomind.agentschedule.repository.AgentUserSkillRepository;
import com.ontomind.agentschedule.service.AgentUserSkillService;
import com.ontomind.common.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class AgentUserSkillServiceImpl implements AgentUserSkillService {

    private final AgentUserSkillRepository repository;

    @Override
    public List<AgentUserSkill> listSkills(String username) {
        return repository.findByUsernameOrderByCreatedAtDesc(username);
    }

    @Override
    @Transactional
    public AgentUserSkill addSkill(String username, Map<String, Object> data) {
        String skillName = (String) data.get("skillName");
        if (skillName == null || skillName.isBlank()) {
            throw new BusinessException(400, "技能名称不能为空");
        }

        // 已存在则直接返回
        return repository.findByUsernameAndSkillName(username, skillName)
                .orElseGet(() -> {
                    AgentUserSkill skill = AgentUserSkill.builder()
                            .username(username)
                            .skillName(skillName)
                            .description((String) data.get("description"))
                            .tag((String) data.get("tag"))
                            .prompt((String) data.get("prompt"))
                            .build();
                    AgentUserSkill saved = repository.save(skill);
                    log.info("Agent用户技能添加成功: {} ({})", saved.getSkillName(), saved.getId());
                    return saved;
                });
    }

    @Override
    @Transactional
    public void removeSkill(String username, String skillName) {
        repository.deleteByUsernameAndSkillName(username, skillName);
        log.info("Agent用户技能删除成功: {}", skillName);
    }
}
