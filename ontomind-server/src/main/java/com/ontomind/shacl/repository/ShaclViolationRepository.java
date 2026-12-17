package com.ontomind.shacl.repository;

import com.ontomind.shacl.model.ShaclViolation;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface ShaclViolationRepository extends JpaRepository<ShaclViolation, String> {

    List<ShaclViolation> findByOntologyId(String ontologyId);

    List<ShaclViolation> findByGraphUri(String graphUri);

    List<ShaclViolation> findByGraphUriAndSeverity(String graphUri, String severity);

    List<ShaclViolation> findByOntologyIdAndSeverity(String ontologyId, String severity);

    void deleteByGraphUri(String graphUri);

    void deleteByOntologyId(String ontologyId);
}
