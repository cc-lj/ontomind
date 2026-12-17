package com.ontomind.iam.model;

import jakarta.persistence.*;
import lombok.*;

/**
 * 组成员（user_id 引用归一化 iam_identity.id）。
 */
@Data
@Entity
@Table(name = "iam_group_member")
@IdClass(IamGroupMemberId.class)
@NoArgsConstructor
@AllArgsConstructor
public class IamGroupMember {

    @Id
    @Column(name = "group_id", nullable = false, length = 36)
    private String groupId;

    @Id
    @Column(name = "user_id", nullable = false, length = 36)
    private String userId;
}
