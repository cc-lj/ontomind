package com.ontomind.shacl.repository;

import com.ontomind.shacl.model.ShaclShape;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface ShaclShapeRepository extends JpaRepository<ShaclShape, String> {

    Optional<ShaclShape> findByGraphUri(String graphUri);

    List<ShaclShape> findByOntologyId(String ontologyId);
}
