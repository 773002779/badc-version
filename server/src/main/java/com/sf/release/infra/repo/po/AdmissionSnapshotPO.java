package com.sf.release.infra.repo.po;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.Instant;

/**
 * Persistence object for {@code admission_snapshot} (V21): the immutable record of one 生产准入
 * decision (tech design 4.5).
 *
 * <p>The columns that must be queried or compared are real columns; the lists that are evidence
 * only ({@code freeze_ids}, {@code waiver_ids}, {@code chain_json}) are TEXT holding JSON. A
 * resubmission inserts a new row instead of updating this one, which is what makes the snapshot
 * trustworthy for audit and for the executor (design 4.6: the executor compares the snapshot, it
 * does not re-evaluate the window).
 *
 * <p>{@code submitted_by} (V23) records who submitted the generation: a resubmission is a new
 * snapshot by (possibly) another submitter, and the approval flow refuses self-approval from the
 * value stored here. Snapshots written before V23 have none, so the rule cannot be checked for them
 * — the column is not backfilled with a guess.
 */
@TableName("admission_snapshot")
public class AdmissionSnapshotPO {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private Long orderId;
    private Long itemId;

    /**
     * The user id that submitted (or resubmitted) the release (V23). It is the evidence the approval
     * flow uses to refuse self-approval (design 4.4: 禁止自审). A snapshot written before V23 has no
     * submitter, so the rule cannot be checked for it.
     */
    private String submittedBy;

    private Instant plannedReleaseTime;
    private Boolean inWindow;
    private Long windowId;
    private Boolean frozen;
    private String freezeIds;
    private String maxSeverity;
    private String checkConclusion;
    private String waiverIds;
    private String testConclusion;
    private String testPassBy;
    private String oaTicketNo;
    private String imageDigest;
    private Boolean advisory;
    private String chainJson;
    private Instant createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getOrderId() {
        return orderId;
    }

    public void setOrderId(Long orderId) {
        this.orderId = orderId;
    }

    public Long getItemId() {
        return itemId;
    }

    public void setItemId(Long itemId) {
        this.itemId = itemId;
    }

    public String getSubmittedBy() {
        return submittedBy;
    }

    public void setSubmittedBy(String submittedBy) {
        this.submittedBy = submittedBy;
    }

    public Instant getPlannedReleaseTime() {
        return plannedReleaseTime;
    }

    public void setPlannedReleaseTime(Instant plannedReleaseTime) {
        this.plannedReleaseTime = plannedReleaseTime;
    }

    public Boolean getInWindow() {
        return inWindow;
    }

    public void setInWindow(Boolean inWindow) {
        this.inWindow = inWindow;
    }

    public Long getWindowId() {
        return windowId;
    }

    public void setWindowId(Long windowId) {
        this.windowId = windowId;
    }

    public Boolean getFrozen() {
        return frozen;
    }

    public void setFrozen(Boolean frozen) {
        this.frozen = frozen;
    }

    public String getFreezeIds() {
        return freezeIds;
    }

    public void setFreezeIds(String freezeIds) {
        this.freezeIds = freezeIds;
    }

    public String getMaxSeverity() {
        return maxSeverity;
    }

    public void setMaxSeverity(String maxSeverity) {
        this.maxSeverity = maxSeverity;
    }

    public String getCheckConclusion() {
        return checkConclusion;
    }

    public void setCheckConclusion(String checkConclusion) {
        this.checkConclusion = checkConclusion;
    }

    public String getWaiverIds() {
        return waiverIds;
    }

    public void setWaiverIds(String waiverIds) {
        this.waiverIds = waiverIds;
    }

    public String getTestConclusion() {
        return testConclusion;
    }

    public void setTestConclusion(String testConclusion) {
        this.testConclusion = testConclusion;
    }

    public String getTestPassBy() {
        return testPassBy;
    }

    public void setTestPassBy(String testPassBy) {
        this.testPassBy = testPassBy;
    }

    public String getOaTicketNo() {
        return oaTicketNo;
    }

    public void setOaTicketNo(String oaTicketNo) {
        this.oaTicketNo = oaTicketNo;
    }

    public String getImageDigest() {
        return imageDigest;
    }

    public void setImageDigest(String imageDigest) {
        this.imageDigest = imageDigest;
    }

    /**
     * Whether the owning system was not online yet when this snapshot was written (V41). Stored, not
     * recomputed: a later online/offline transition must not reinterpret a past submission.
     */
    public Boolean getAdvisory() {
        return advisory;
    }

    public void setAdvisory(Boolean advisory) {
        this.advisory = advisory;
    }

    public String getChainJson() {
        return chainJson;
    }

    public void setChainJson(String chainJson) {
        this.chainJson = chainJson;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}