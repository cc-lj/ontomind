package com.ontomind.ontology.repository;

import com.ontomind.ontology.model.Ontology;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface OntologyRepository extends JpaRepository<Ontology, String> {
    List<Ontology> findByTenantId(String tenantId);
    List<Ontology> findByTenantIdAndIndustryOntology(String tenantId, Ontology.IndustryOntology industryOntology);

    @Query("SELECT COUNT(DISTINCT o.name) FROM Ontology o")
    long countDistinctNames();
}
