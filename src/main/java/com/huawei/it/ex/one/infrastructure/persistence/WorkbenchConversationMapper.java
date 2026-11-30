/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.persistence;

import com.huawei.it.ex.one.application.integration.workbench.WorkbenchConversationRepository;

import org.apache.ibatis.annotations.Mapper;

import java.util.List;

@Mapper
public interface WorkbenchConversationMapper extends WorkbenchConversationRepository {
    /** Find an open request for the same task and owner.
     * @param key Ownership and operation coordinates.
     */
    Link findOpen(OpenKey key);

    /** Resolve a session owned by the caller.
     * @param key Ownership and operation coordinates.
     */
    Link findLink(SessionKey key);

    /** Serialize task-level membership, control and private-session decisions.
     * @param key Ownership and operation coordinates.
     */
    String lockTask(TaskKey key);

    /** Read only a non-deleted task visible to this actor.
     * @param key Ownership and operation coordinates.
     */
    Task visibleTask(TaskKey key);

    /** Read the owner's live sessions after the scoped cursor.
     * @param key Ownership and operation coordinates.
     */
    List<PageItem> page(PageKey key);

    /** Insert a new personal link in the chat creation transaction.
     * @param key Ownership and operation coordinates.
     */
    int insertPersonal(NewLink key);

    /** Release only a deleted session's own association.
     * @param key Ownership and operation coordinates.
     */
    int unlinkDeleted(SessionKey key);

    /** Record an admitted control or successfully opened session.
     * @param key Ownership and operation coordinates.
     */
    int audit(AuditWrite key);

    /** Find the control previously admitted for this owner and request.
     * @param key Ownership and operation coordinates.
     */
    Control priorControl(OpenKey key);

    /** Find the admitted control for an actual run, not from its metadata.
     * @param key Ownership and operation coordinates.
     */
    Control runControl(RunKey key);

    /** Read the original persisted start receipt.
     * @param key Ownership and operation coordinates.
     */
    Start firstEvent(RunKey key);

    /** Verify the actual run and its owner's active SOURCE link.
     * @param key Ownership and operation coordinates.
     */
    int sourceMatches(ReferenceKey key);
}
