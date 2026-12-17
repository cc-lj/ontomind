package com.ontomind.iam;

/**
 * 授权动作。READ/WRITE/DELETE 对应 SPARQL 的 SELECT / INSERT / DELETE。
 */
public enum Action {
    READ, WRITE, DELETE, ADMIN, EXECUTE
}
