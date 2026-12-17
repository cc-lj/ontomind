package com.ontomind.shacl.service.impl;

import com.ontomind.common.exception.BusinessException;
import com.ontomind.shacl.engine.ShaclEngine;
import com.ontomind.shacl.model.ShaclShape;
import com.ontomind.shacl.repository.ShaclShapeRepository;
import com.ontomind.shacl.service.ShaclShapeService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.riot.RiotException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class ShaclShapeServiceImpl implements ShaclShapeService {

    private final ShaclShapeRepository repository;

    @Override
    public List<ShaclShape> findAll() {
        return repository.findAll();
    }

    @Override
    public ShaclShape findById(String id) {
        return repository.findById(id)
                .orElseThrow(() -> new BusinessException("SHACL 形状不存在: " + id));
    }

    @Override
    public ShaclShape getByGraphUri(String graphUri) {
        return repository.findByGraphUri(graphUri).orElse(null);
    }

    @Override
    public ShaclShape getByOntologyId(String ontologyId) {
        List<ShaclShape> shapes = repository.findByOntologyId(ontologyId);
        return shapes.isEmpty() ? null : shapes.get(0);
    }

    @Override
    @Transactional
    public ShaclShape upsertForOntology(String ontologyId, String name, String ttlContent) {
        if (ontologyId == null || ontologyId.isBlank()) {
            throw new BusinessException(400, "ontologyId 不能为空");
        }
        ShaclShape existing = getByOntologyId(ontologyId);
        if (existing == null) {
            ShaclShape shape = ShaclShape.builder()
                    .ontologyId(ontologyId)
                    .name(name)
                    .ttlContent(ttlContent)
                    .build();
            return create(shape);
        }
        // TTL 未变化则跳过，避免无谓的版本 +1
        if (existing.getTtlContent() != null && existing.getTtlContent().equals(ttlContent)
                && java.util.Objects.equals(existing.getName(), name)) {
            return existing;
        }
        ShaclShape patch = ShaclShape.builder()
                .ontologyId(ontologyId)
                .name(name)
                .ttlContent(ttlContent)
                .build();
        return update(existing.getId(), patch);
    }

    @Override
    @Transactional
    public ShaclShape create(ShaclShape shape) {
        boolean hasGraphUri = shape.getGraphUri() != null && !shape.getGraphUri().isBlank();
        boolean hasOntology = shape.getOntologyId() != null && !shape.getOntologyId().isBlank();
        if (!hasGraphUri && !hasOntology) {
            throw new BusinessException(400, "graphUri 与 ontologyId 至少需提供一个");
        }
        if (hasGraphUri && repository.findByGraphUri(shape.getGraphUri()).isPresent()) {
            throw new BusinessException(400, "该本体实例已存在 SHACL 形状，请使用更新");
        }
        if (hasOntology && !repository.findByOntologyId(shape.getOntologyId()).isEmpty()) {
            throw new BusinessException(400, "该本体已存在 SHACL 形状，请使用更新");
        }
        validateShapeTtl(shape.getTtlContent());
        shape.setId(null);
        shape.setVersion(1);
        return repository.save(shape);
    }

    @Override
    @Transactional
    public ShaclShape update(String id, ShaclShape shape) {
        ShaclShape existing = findById(id);
        validateShapeTtl(shape.getTtlContent());
        // 唯一性校验：改动的 graphUri / ontologyId 不能与其它形状冲突
        String newGraphUri = shape.getGraphUri();
        if (newGraphUri != null && !newGraphUri.isBlank()) {
            repository.findByGraphUri(newGraphUri)
                    .filter(other -> !other.getId().equals(id))
                    .ifPresent(other -> {
                        throw new BusinessException(400, "该本体实例已存在 SHACL 形状，请使用更新");
                    });
        }
        String newOntologyId = shape.getOntologyId();
        if (newOntologyId != null && !newOntologyId.isBlank()) {
            repository.findByOntologyId(newOntologyId).stream()
                    .filter(other -> !other.getId().equals(id))
                    .findFirst()
                    .ifPresent(other -> {
                        throw new BusinessException(400, "该本体已存在 SHACL 形状，请使用更新");
                    });
        }
        existing.setName(shape.getName());
        existing.setGraphUri(newGraphUri);
        existing.setOntologyId(newOntologyId);
        existing.setTtlContent(shape.getTtlContent());
        existing.setVersion((existing.getVersion() == null ? 1 : existing.getVersion()) + 1);
        return repository.save(existing);
    }

    @Override
    @Transactional
    public void delete(String id) {
        if (!repository.existsById(id)) {
            throw new BusinessException("SHACL 形状不存在: " + id);
        }
        repository.deleteById(id);
    }

    /** 保存前校验：TTL 语法合法 + 禁 sh:sparql（形状编写禁令统一入口）。 */
    private void validateShapeTtl(String ttl) {
        if (ttl == null || ttl.isBlank()) {
            throw new BusinessException(400, "ttlContent 不能为空");
        }
        try {
            ShaclEngine.parseShapesGraphRejectingSparql(ttl);
        } catch (RiotException e) {
            throw new BusinessException(400, "SHACL 形状 TTL 语法非法: " + e.getMessage());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(400, e.getMessage());
        }
    }
}
