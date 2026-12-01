# MEMORY.md

## Literature / Recitation
- **2026-11-28**: User requested a recitation of **《滕王阁序》** by **王勃** (Tang dynasty).
  - The recitation was interrupted after the line: **“千里逢迎，高朋满座”**.
  - If resumed, continue from the text immediately following this line.

## Travel System / User Profile
- User’s employee ID in the travel system (`empNo`) is **E0001**.
- Travel query tool: `query_my_trip_tool`
  - **Does not support input parameters**: no `startDate`, `endDate`, `status`, or `empNo` filtering.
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
  - If a non-draft order needs correction or a missing segment needs to be supplemented, create a new order or follow the appropriate manual / administrator process.
- `travelOrderAgent` cannot delete or void travel orders.
  - Deletion / voiding must be performed by the user in the Web/App interface or through an administrator if required.
- When correcting a draft, update it in place rather than creating duplicate new orders.
- **User preference**: before creating a new travel request, first query current visible orders and confirm no date conflict; if confirmed no conflict, user authorizes creating a new draft.
- **Relative-date convention**: in the 2026-11-29 context, “明天” means **2026-11-30**; “大概两天” from departure day is treated as **departure day + next day**, e.g. **2026-11-30 to 2026-12-01**, unless user clarifies otherwise.

## Current Travel Orders Snapshot — E0001, Latest 2026-12-01 Query
As of the latest `query_my_trip_tool` check on **2026-12-01**, only **3 visible orders** were returned for **E0001**:

### TRV-20261129-8D7BC967
- Route: **苏州 → 上海**
- Dates: **2026-11-30 to 2026-12-01** (`endDate` explicitly set)
- Purpose: **门店选址考察**
- Status: **PENDING_APPROVAL / 审批中**
- This was originally **DRAFT / 未提交** on 2026-11-29, but the user later confirmed submission through the confirmation card. Treat it as approval-in-progress only because the status actually changed.

### TRV-20261128-0001
- Route: **北京 → 上海**
- Dates: **2026-12-05 to 2026-12-07**
- Purpose: **华东客户技术交流**
- Status: **APPROVED / 已审批通过**
- This approved order cannot be modified through the agent.

### TRV-20261128-0002
- Route: **上海 → 杭州**
- Dates: **2026-12-12 to 2026-12-13**
- Purpose: **产品架构评审**
- Status: **DRAFT / 未提交**
- Submission must be performed manually by the user in Web/App unless a valid submission mechanism becomes available.

## Orders Previously Active but Absent from Recent Queries
These orders existed earlier but were **not returned** by `query_my_trip_tool` in the 2026-11-29 and 2026-12-01 checks. Their absence does **not** prove deletion, voiding, or completion; verify in the actual system if needed.

### TRV-20261128-A22F5B6E
- Route: **上海 → 宣城**
- Dates: **2026-11-30 to 2026-12-03**
- Purpose: **厂房规划建设**
- Last known status before disappearance: **PENDING_APPROVAL / 审批中**
- It was created as a draft via `apply_trip_tool`, and the user confirmed submission through the confirmation card.
- Because it was no longer DRAFT, it could not be modified via `update_trip_tool` if it still existed.
- If this order is actually still valid, it overlaps with **TRV-20261129-8D7BC967** during **2026-11-30 to 2026-12-01**.

### TRV-20261128-7CF60AD6
- Route: **苏州 → 杭州**
- Original dates: **2026-11-29 to 2026-11-29** (same-day round trip)
- Corrected dates: **depart 2026-11-28, return 2026-11-29**
- Purpose: **甲方商务宴请**
- Last known status before disappearance: **DRAFT / 未提交**
- The date correction was made in place via `update_trip_tool`, and a confirmation card was re-pushed.
- It was still pending user confirmation / manual submission before disappearing from query results.

### TRV-20261128-34589061
- Route: **上海 → 合肥**
- Departure date: **2026-11-30**
- Return date: **empty / not set**
- Purpose: **甲方商务会谈**
- Last known status: **DRAFT / 未送审**
- It disappeared from visible query results by the 2026-11-28 check and was still not returned in later queries.
- If the user did not intentionally remove it, suggest checking **History / Reimbursement / voided records** or contacting a travel administrator.

## Known Itinerary Conflicts / Open Decisions
- The earlier **2026-11-30 departure conflict** between:
  - **TRV-20261128-34589061**: 上海 → 合肥, open return date; and
  - **TRV-20261128-A22F5B6E**: 上海 → 宣城, 2026-11-30 to 2026-12-03  
  was considered resolved only because the Hefei order disappeared from visible query results. This disappearance has **not** been confirmed as intentional or final.
- If **TRV-20261128-A22F5B6E** still exists, it conflicts with **TRV-20261129-8D7BC967** during **2026-11-30 to 2026-12-01**. The “no conflict” conclusion based on tool queries applies **only** to orders actually returned by `query_my_trip_tool`.
- Travel chain gap around **杭州 / 上海**:
  - If **TRV-20261128-7CF60AD6** ended in 杭州 on **2026-11-29**, and **TRV-20261128-A22F5B6E** started from 上海 on **2026-11-30**, there is no visible order covering **杭州 → 上海**.
  - This creates a reimbursement / itinerary-link risk.
- Travel chain gap around **宣城 / 北京 / 上海**:
  - **TRV-20261128-A22F5B6E** ended in 宣城 on **2026-12-03**.
  - **TRV-20261128-0001** starts from 北京 on **2026-12-05**.
  - There is no visible order covering **宣城 → 上海 / 北京** between **2026-12-03** and **2026-12-05**.
  - Because **TRV-20261128-0001** is APPROVED and **TRV-20261128-A22F5B6E** was PENDING_APPROVAL, any correction or supplement likely requires a new appropriate draft or manual / administrator adjustment.
- **TRV-20261129-8D7BC967** is currently **PENDING_APPROVAL**; **TRV-20261128-0002** is still **DRAFT** and must be treated as unsubmitted unless its status actually changes.
- **新需求待确认（未创建）**: User wants to go to **Hong Kong** from **2026-12-03** for a contract signing, approximately **three days (12-03 to 12-05)**.
  - This has a hard conflict with **TRV-20261128-0001** if the Hong Kong return is on **2026-12-05**, because order 0001 requires departure from **北京** on **2026-12-05**.
  - Options:
    1. Compress Hong Kong trip to **12-03 to 12-04**.
    2. Shift Hong Kong trip to **12-02 to 12-04** while keeping three days and avoiding the 12-05 Beijing conflict.
    3. Change / adjust already-approved order **TRV-20261128-0001**, which the agent cannot do directly.
  - Current origin city is inferred as **上海**, based on the 11-30 to 12-01 Suzhou → Shanghai itinerary drop-off and the 12-12 Shanghai → Hangzhou order; no Hong Kong order exists yet.
  - If the user keeps a **12-05 Hong Kong return**, there is no visible order supporting **Hong Kong → Beijing**, creating reimbursement / itinerary-link risk.
- **Data correction (2026-12-01)**: `TRV-20261128-0001` (北京 → 上海, 华东客户技术交流, APPROVED) now returns **2026-12-02 to 2026-12-04**, not the previously recorded 12-05 to 12-07. Two consecutive `query_my_trip_tool` calls agreed on 12-02~12-04; treat that as current truth. This removes the old "12-05 Beijing hard conflict" assumption.
- **New order created 2026-12-01**: `TRV-20261201-A42A12A2` — 上海 → 香港, **2026-12-07 to 2026-12-09**, reason 赴港签订合同, status **DRAFT** (not yet submitted). endDate was explicitly set (not empty).
- Origin city for the Hong Kong trip was **inferred as 上海** because 0001 lands in 上海 on 12-04 with 12-05/12-06 free; same-city衔接, no gap segment needed between 12-04 and 12-07.
- Still open: no order covers the return leg after **12-09** (e.g. 香港 → 上海/苏州) if the user needs it; user has not decided.
- `TRV-20261128-0002` (上海 → 杭州, 12-12~12-13) remains **DRAFT / unsubmitted**.
- Pending user action: click the confirmation card for `TRV-20261201-A42A12A2` to actually send it for approval; agent cannot submit arbitrary drafts.

- **Status change confirmed 2026-12-01**: `TRV-20261201-A42A12A2` (上海→香港, 12-07~12-09, 赴港签订合同) moved from DRAFT to **PENDING_APPROVAL** after the user clicked the confirmation card. It is genuinely in approval now.
- `TRV-20261128-0001` re-confirmed on 2026-12-01 as **2026-12-02 ~ 2026-12-04** (APPROVED), stable across queries.
- New user request (2026-12-01): another **one-day** trip in the week of **2026-12-14 ~ 2026-12-20**. Destination, exact date, and reason not yet provided; no order created yet. That whole week is free of conflicts, but **12-13 (end of 上海→杭州 draft 0002) is immediately adjacent**, so 12-14 has zero buffer.
- Linkage gap risk flagged: after 0002 lands in 杭州 on 12-13, there is no 杭州→上海 segment. For the 12-14~12-20 one-day trip, prefer **originCity = 杭州**, or add a separate 杭州→上海 order.
- Second open gap: no order covers the return leg after **12-09** (香港→上海/苏州).
