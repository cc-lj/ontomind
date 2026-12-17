package com.ontomind.ha.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 读本 pod 的主备角色：k8s Downward API 把 pod label {@code role} / {@code active} 挂成文件实时读
 * （env 在 pod 启动后不可变，不能承载切主变更，见设计 §6.4.1）。
 *
 * <p>compose 单机无这些文件，回退默认值（role=unknown、active=false），状态接口照常可用。</p>
 */
@Slf4j
@Component
public class HaRoleReader {

    /** Downward API 挂载目录（label 文件），见 deploy/k8s/50-server.yaml 的 ha-role volume。 */
    private static final String HA_LABEL_DIR = "/etc/ontomind/ha";

    /** 当前节点角色（primary / standby / unknown） */
    public String role() {
        return readLabel("role", "unknown");
    }

    /** 是否当前 active（切主后新主返回 true） */
    public boolean isActive() {
        return "true".equalsIgnoreCase(readLabel("active", "false"));
    }

    /** 读 Downward API 挂出的 label 文件，缺失/空/异常时回退默认值。 */
    public String readLabel(String name, String defaultValue) {
        try {
            Path p = Paths.get(HA_LABEL_DIR, name);
            if (!Files.isRegularFile(p)) {
                return defaultValue;
            }
            String value = Files.readString(p).trim();
            return value.isEmpty() ? defaultValue : value;
        } catch (Exception e) {
            log.warn("读取 HA label 文件 {}/{} 失败: {}", HA_LABEL_DIR, name, e.getMessage());
            return defaultValue;
        }
    }
}
