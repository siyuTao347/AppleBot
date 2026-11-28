# MEMORY.md

## Literature / Recitation
- **2026-11-28**: User requested a recitation of **《滕王阁序》** by **王勃** (Tang dynasty).
  - The recitation was interrupted after the line: **“千里逢迎，高朋满座”**.
  - If resumed, continue from the text immediately following this line.

## Travel System / User Profile
- User’s employee ID in the travel system (`empNo`) is **E0001**.
- Travel query tool: `query_my_trip_tool`
  - **Does not support any input parameters**: no `startDate`, `endDate`, `status`, or `empNo` filtering.
  - Returns only the user’s current / visible travel orders relevant to the agent; it does **not** return deleted, voided, historical completed, or reimbursement records.
  - Returned fields are limited to: `orderNo`, `userId`, `empNo`, `originCity`, `destCity`, `startDate`, `endDate`, `reason`, `status`.
  - **Does not return** amount, reimbursement amount, submission time, approver, approval-flow details, or status-change reasons.
- Historical completed travel orders and reimbursement records are outside the scope of `travelOrderAgent` and its tools.
  - They must be retrieved via the travel system web portal’s **History / Reimbursement** module, or by contacting a travel administrator for export.

## Travel Order Tooling Rules
- `apply_trip_tool` **creates draft travel orders**. It may trigger a confirmation card; if the user clicks confirm on that card, the newly created order can be sent for approval.
- The `travelOrderAgent` toolset has no general-purpose `submit`, `sendToApproval`, or similar interface for arbitrary existing drafts.
- Existing drafts may require manual submission by the user in the travel system Web/App under **“My Drafts / 我的草稿”**, especially if the original confirmation card is stale or unavailable.
- **Do not report “submitted for approval” unless the order status has actually changed to APPROVED / PENDING_APPROVAL / 审批中 / equivalent.**
- `apply_trip_tool` allows `endDate` to be empty. An empty return date leaves the itinerary open and may cause overlap or approval issues; prompt the user to complete the return date when appropriate.
- `update_trip_tool` **can only modify orders whose status is DRAFT**.
  - It cannot modify `PENDING_APPROVAL`, `APPROVED`, or other non-draft statuses.
  - If a non-draft order needs correction or a missing segment needs to be supplemented, create a new order or follow the appropriate manual process.
- `travelOrderAgent` cannot delete or void travel orders.
  - Deletion / voiding must be performed by the user in the Web/App interface or through an administrator if required.
- When correcting a draft, update it in place rather than creating duplicate new orders.

## Travel Order Snapshot — 2026-11-28 (E0001)
Latest known state after the 2026-11-28 query: **3 visible orders** under E0001.

### TRV-20261128-0001
- Route: **北京 → 上海**
- Dates: **2026-12-05 to 2026-12-07**
- Purpose: **华东客户技术交流**
- Status: **APPROVED / 已审批通过**
- This approved order cannot be modified through the agent.

### TRV-20261128-A22F5B6E
- Route: **上海 → 宣城**
- Dates: **2026-11-30 to 2026-12-03**
- Duration: 4 days including departure day
- Purpose: **厂房规划建设**
- Status: **PENDING_APPROVAL / 审批中**
- Originally created as a draft via `apply_trip_tool`; user confirmed submission through the confirmation card.
- Because it is no longer DRAFT, it cannot be modified via `update_trip_tool`.

### TRV-20261128-0002
- Route: **上海 → 杭州**
- Dates: **2026-12-12 to 2026-12-13**
- Purpose: **产品架构评审**
- Status: **DRAFT / 未提交**
- No known time conflict with current visible orders.
- This is currently the only known unsubmitted draft.
- Submission must be performed manually by the user in Web/App unless a valid submission mechanism becomes available.

### TRV-20261128-34589061
- Route: **上海 → 合肥**
- Departure date: **2026-11-30**
- Return date: **not set / empty**
- Purpose: **甲方商务会谈**
- Previous status: DRAFT / 未送审
- Latest status: **No longer appears in `query_my_trip_tool` results**.
- The reason for disappearance is unknown: it may have been deleted, voided, or otherwise removed, but this has not been confirmed.
- `query_my_trip_tool` does not return deleted/voided records or status-change reasons.
- If the user did not intentionally remove it, suggest checking **History / Reimbursement / voided records** or contacting a travel administrator.

## Known Itinerary Conflicts / Open Decisions
- The previous **2026-11-30 departure conflict** between:
  - **TRV-20261128-34589061**: 上海 → 合肥, open return date; and
  - **TRV-20261128-A22F5B6E**: 上海 → 宣城, 2026-11-30 to 2026-12-03  
  has been resolved in the latest query because the Hefei order disappeared from active results.
- The disappearance of TRV-20261128-34589061 should not be assumed to be intentional or correct; verify if needed.
- Remaining itinerary-chain issue:
  - **TRV-20261128-A22F5B6E** ends in **宣城** on **2026-12-03**.
  - **TRV-20261128-0001** starts from **北京** on **2026-12-05**.
  - There is no travel order covering **宣城 → 上海 / 北京** between **2026-12-03** and **2026-12-05**.
  - Because TRV-20261128-0001 is APPROVED and TRV-A22F5B6E is PENDING_APPROVAL, any correction or supplement should likely be handled by creating a new appropriate draft or by user/admin manual adjustment.
- TRV-20261128-0002 remains pending manual submission and should not be treated as submitted unless its status changes.
- Travel Order Snapshot — 2026-11-28 (E0001) 新增：TRV-20261128-7CF60AD6
  - 行程：苏州 → 杭州
  - 日期：2026-11-29 至 2026-11-29（当天往返）
  - 事由：甲方商务宴请
  - 状态：DRAFT / 未提交，已触发确认卡片，等待用户点击「确认提交」后才会流转为 PENDING_APPROVAL。
  - 与既有行程日期无重叠；但 11-29 结束于杭州、11-30 宣城行程从上海出发，衔接需用户自行留意。

- 更正（2026-11-28）：TRV-20261128-7CF60AD6（苏州 → 杭州，甲方商务宴请）日期已通过 update_trip_tool 原地修正为 **2026-11-28 出发、2026-11-29 返回**（此前误填为 11-29 当天往返）。当前状态仍为 DRAFT，确认卡片已重新推送，等待用户点击「确认提交」。
- 待办提醒：11-29 结束于杭州，11-30 的 TRV-20261128-A22F5B6E 从上海出发，**杭州 → 上海** 空档段无差旅单覆盖，存在报销缺口风险；且该宣城单已为 PENDING_APPROVAL，agent 无法修改，需人工流程。
