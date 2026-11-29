package com.sf.release.infra.repo.po;

/**
 * Read-only projection of one duty-matrix assignment joined to its member (Task 10A fix): the
 * subsystem, role, 工号 and display name in <strong>one</strong> statement, so the by-user lookup
 * never has to pre-filter candidates through the 20-row type-ahead directory.
 *
 * <p>It is not an aggregate and has no behaviour; the application service turns it into the read
 * view. Column aliases are camelCase so the automatic mapping needs no result map.
 */
public class MatrixUserRow {

    private Long subsystemId;
    private String userId;
    private String role;
    private String userName;

    public Long getSubsystemId() {
        return subsystemId;
    }

    public void setSubsystemId(Long subsystemId) {
        this.subsystemId = subsystemId;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public String getUserName() {
        return userName;
    }

    public void setUserName(String userName) {
        this.userName = userName;
    }
}
