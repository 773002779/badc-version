package com.sf.release.web.dto;

import java.util.List;

/**
 * Request body of {@code PUT /api/v1/matrix?subsystemId=}: the complete replacement set of the
 * duty matrix. Each row is a persisted role name ({@code PM} … {@code BACKUP_OPS}) and a member
 * 工号; the response is the saved matrix in the same shape as the GET endpoint.
 */
public final class MatrixDtos {

    private MatrixDtos() {
    }

    /** One assignment of the save form. */
    public record RowRequest(String role, String userId) {
    }

    /**
     * The whole replacement set. An omitted body or {@code rows: null} is 40000 (an omitted field
     * must never wipe data); only an explicit empty array ({@code rows: []}) clears the matrix.
     */
    public record SaveMatrixRequest(List<RowRequest> rows) {
    }

    /**
     * Members of one role after a per-role replacement ({@code PUT /api/v1/matrix/{id}/roles/{role}}).
     * An omitted field is 40000; an explicit empty array clears the role.
     */
    public record SaveRoleRequest(List<String> userIds) {
    }
}
