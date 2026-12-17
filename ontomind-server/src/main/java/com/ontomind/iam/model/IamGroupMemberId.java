package com.ontomind.iam.model;

import java.io.Serializable;

/**
 * iam_group_member 复合主键。
 */
public class IamGroupMemberId implements Serializable {
    private String groupId;
    private String userId;

    public IamGroupMemberId() {
    }

    public IamGroupMemberId(String groupId, String userId) {
        this.groupId = groupId;
        this.userId = userId;
    }
}
