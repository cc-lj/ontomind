package com.ontomind.agentschedule.repository;

import com.ontomind.agentschedule.model.AgentUserSkill;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface AgentUserSkillRepository extends JpaRepository<AgentUserSkill, String> {

    List<AgentUserSkill> findByUsernameOrderByCreatedAtDesc(String username);

    Optional<AgentUserSkill> findByUsernameAndSkillName(String username, String skillName);

    void deleteByUsernameAndSkillName(String username, String skillName);
}
