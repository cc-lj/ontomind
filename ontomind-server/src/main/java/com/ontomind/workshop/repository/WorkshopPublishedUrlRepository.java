package com.ontomind.workshop.repository;

import com.ontomind.workshop.model.WorkshopPublishedUrl;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface WorkshopPublishedUrlRepository extends JpaRepository<WorkshopPublishedUrl, String> {

    List<WorkshopPublishedUrl> findByAppIdOrderByCreatedAtDesc(String appId);

    List<WorkshopPublishedUrl> findBySlugAndStatus(String slug, WorkshopPublishedUrl.UrlStatus status);
}
