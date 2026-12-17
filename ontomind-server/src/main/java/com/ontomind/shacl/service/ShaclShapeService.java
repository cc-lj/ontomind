package com.ontomind.shacl.service;

import com.ontomind.shacl.model.ShaclShape;

import java.util.List;

public interface ShaclShapeService {

    List<ShaclShape> findAll();

    ShaclShape findById(String id);

    /** 按 graphUri（本体实例命名图）维度取形状；无则返回 null */
    ShaclShape getByGraphUri(String graphUri);

    /** 按 ontologyId 取形状（模式级合同，取首条）；无则返回 null */
    ShaclShape getByOntologyId(String ontologyId);

    /** 按 ontologyId 维度创建或更新形状（自动派生合同用，TTL 变化时版本 +1） */
    ShaclShape upsertForOntology(String ontologyId, String name, String ttlContent);

    ShaclShape create(ShaclShape shape);

    /** 更新形状并版本 +1 */
    ShaclShape update(String id, ShaclShape shape);

    void delete(String id);
}
