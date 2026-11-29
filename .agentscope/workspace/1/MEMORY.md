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

## Current Travel Order Snapshot — E0001, 2026-11-29 Query
As of the latest `query_my_trip_tool` check on **2026-11-29**, only **3 visible orders** were returned for **E0001**:

### TRV-20261129-8D7BC967
- Route: **苏州 → 上海**
- Dates: **2026-11-30 to 2026-12-01** (`endDate` explicitly set)
- Purpose: **门店选址考察**
- Status: **DRAFT / 未提交**
- A confirmation card was triggered, but the order must **not** be treated as submitted unless its status changes.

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

## Orders Previously Active but Absent from the 2026-11-29 Query
These orders existed earlier but were **not returned** by `query_my_trip_tool` on 2026-11-29. Their absence does **not** prove deletion, voiding, or completion; verify in the actual system if needed.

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
- It disappeared from visible query results by the 2026-11-28 check.
- `query_my_trip_tool` does not return deleted/voided records or status-change reasons.
- If the user did not intentionally remove it, suggest checking **History / Reimbursement / voided records** or contacting a travel administrator.

## Known Itinerary Conflicts / Open Decisions
- The earlier **2026-11-30 departure conflict** between:
  - **TRV-20261128-34589061**: 上海 → 合肥, open return date; and
  - **TRV-20261128-A22F5B6E**: 上海 → 宣城, 2026-11-30 to 2026-12-03  
  was considered resolved only because the Hefei order disappeared from visible query results. This disappearance has **not** been confirmed as intentional or final.
- If **TRV-20261128-A22F5B6E** still exists, it conflicts with **TRV-20261129-8D7BC967** during **2026-11-30 to 2026-12-01**. The “no conflict” conclusion based on the 2026-11-29 query applies **only** to orders returned by `query_my_trip_tool`.
- Travel chain gap around **杭州 / 上海**:
  - If **TRV-20261128-7CF60AD6** ended in 杭州 on **2026-11-29**, and **TRV-20261128-A22F5B6E** started from 上海 on **2026-11-30**, there is no visible order covering **杭州 → 上海**.
  - This creates a reimbursement / itinerary-link risk.
- Travel chain gap around **宣城 / 北京 / 上海**:
  - **TRV-20261128-A22F5B6E** ended in 宣城 on **2026-12-03**.
  - **TRV-20261128-0001** starts from 北京 on **2026-12-05**.
  - There is no visible order covering **宣城 → 上海 / 北京** between **2026-12-03** and **2026-12-05**.
  - Because **TRV-20261128-0001** is APPROVED and **TRV-20261128-A22F5B6E** was PENDING_APPROVAL, any correction or supplement likely requires a new appropriate draft or manual / administrator adjustment.
- **TRV-20261129-8D7BC967** and **TRV-20261128-0002** are both currently visible DRAFT orders and must be treated as unsubmitted unless their statuses actually change.