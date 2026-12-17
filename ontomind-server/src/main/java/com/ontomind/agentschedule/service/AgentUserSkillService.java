package com.ontomind.agentschedule.service;

import com.ontomind.agentschedule.model.AgentUserSkill;

import java.util.List;
import java.util.Map;

public interface AgentUserSkillService {

    List<AgentUserSkill> listSkills(String username);

    AgentUserSkill addSkill(String username, Map<String, Object> data);

    void removeSkill(String username, String skillName);
}
