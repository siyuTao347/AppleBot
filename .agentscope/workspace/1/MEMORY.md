# MEMORY.md

## Literature / Recitation
- **2026-11-28**: User requested a recitation of **《滕王阁序》** by **王勃** (Tang dynasty).
  - The recitation was interrupted after the line: **“千里逢迎，高朋满座”**.
  - If resumed, continue from the text immediately following this line.

## Travel System / User Profile
- User’s employee ID in the travel system (`empNo`) is **E0001**.
- Travel query tool: `query_my_trip_tool`
  - **Does not support any input parameters**: no `startDate`, `endDate`, `status`, or `empNo` filtering.
  - Returns only the user’s current in-progress / draft travel orders.
  - Returned fields are limited to: `orderNo`, `userId`, `empNo`, `originCity`, `destCity`, `startDate`, `endDate`, `reason`, `status`.
  - **Does not return** amount, reimbursement amount, submission time, approver, or approval-flow details.
- Historical completed travel orders and reimbursement records are outside the scope of `travelOrderAgent` and its tools.
  - They must be retrieved via the travel system web portal’s **History / Reimbursement** module, or by contacting a travel administrator for export.

## Travel Order Tooling Rules
- `apply_trip_tool` **only creates draft travel orders**; it cannot submit or send orders for approval.
- The `travelOrderAgent` toolset has no `submit`, `sendToApproval`, or similar interface.
- Formal submission must be done by the user in the travel system Web/App under “My Drafts”, or by contacting an administrator to enable/approve submission.
- **Do not report “submitted for approval” unless the order status has actually changed to APPROVED / 审批中 / equivalent.**
- `apply_trip_tool` allows `endDate` to be empty. An empty return date leaves the itinerary open and may overlap later approved orders, increasing rejection risk; prompt the user to complete the return date.
- `travelOrderAgent` can only modify draft fields via `update_trip_tool`; it cannot delete or void travel orders.
- Deletion must be performed by the user in the Web/App interface.
- When correcting a draft, update it in place rather than creating duplicate new orders.

## Travel Orders as of 2026-11-28
- As of **2026-11-28**, employee **E0001** has no historical completed travel orders.
- Current known travel orders:

### TRV-20261128-0001
- Route: **北京 → 上海**
- Dates: **2026-12-05 to 2026-12-07**
- Purpose: **华东客户技术交流**
- Status: **已审批通过 / APPROVED**
- This approved order cannot be modified through the agent.

### TRV-20261128-0002
- Route: **上海 → 杭州**
- Dates: **2026-12-12 to 2026-12-13**
- Purpose: **产品架构评审**
- Status: **草稿 / 未提交 / DRAFT**
- No known time conflict with other current orders.
- City linkage appears closed, but the order still requires manual submission by the user.
- Assistant previously offered to help submit this order, but the user has not confirmed; actual submission must be performed by the user unless an explicit submission capability becomes available.

### TRV-20261128-34589061
- Route: **上海 → 合肥**
- Departure date: **2026-11-30**
- Return date: **not set / empty**
- Purpose: **甲方商务会谈**
- Status: **DRAFT / 未送审**
- The missing return date leaves the itinerary open and may cause approval issues.

### TRV-20261128-A22F5B6E
- Route: **上海 → 宣城**
- Dates: **2026-11-30 to 2026-12-03**
- Duration: 4 days including departure day
- Purpose: **厂房规划建设**
- Status: **DRAFT / 未送审**

## Known Itinerary Conflicts / Open Decisions
- **Conflict between TRV-20261128-34589061 and TRV-20261128-A22F5B6E**:
  - Both depart from **上海** on **2026-11-30**.
  - Destinations differ: **合肥** vs **宣城**.
  - The trips are physically mutually exclusive.
  - The Xuancheng draft covers **2026-11-30 to 2026-12-03**, overlapping the open-ended Hefei draft.
  - If both are submitted together, they are likely to be rejected.
- **City-chain gap**:
  - TRV-20261128-A22F5B6E ends in **宣城** on **2026-12-03**.
  - TRV-20261128-0001 begins from **北京** on **2026-12-05**.
  - There is no travel order covering the segment from **宣城 to 上海/北京** between 2026-12-03 and 2026-12-05.
  - Because TRV-20261128-0001 is approved, adjustments should be made on the draft side.
- The `20261128` fragment in order IDs only suggests a possible creation/submission date of **2026-11-28**; this has not been confirmed.
- **差旅单状态更新（2026-11-28 最新查询，E0001 名下共 3 张）**：
  - TRV-20261128-A22F5B6E（上海→宣城，11-30~12-03，厂房规划建设）：已由 DRAFT 变为 **PENDING_APPROVAL（审批中）**，用户在确认卡片中点击了确认提交。
  - TRV-20261128-0001（北京→上海，12-05~12-07，华东客户技术交流）：APPROVED。
  - TRV-20261128-0002（上海→杭州，12-12~12-13，产品架构评审）：**仍为 DRAFT，是唯一未提交的单据**，需用户手动到 Web/App 端「我的草稿」提交。
- **TRV-20261128-34589061（上海→合肥，11-30，endDate 空）已从查询结果中消失**；query_my_trip_tool 不返回已删除/作废记录及状态变更原因，无法确认是用户手动删除、作废还是其他原因，**未做推测**。已建议用户若非自己删除则去「历史记录/已作废」核实。
- **11-30 合肥/宣城出发日撞车冲突已因合肥单消失而解除。**
- 遗留问题（非冲突）：宣城单 12-03 在宣城结束，已批单 0001 于 12-05 从北京出发，「宣城→上海/北京」段无单据覆盖，行程链断裂。
- **重要工具限制补充**：`update_trip_tool` **只能修改 DRAFT 状态的单据**；宣城单已进入 PENDING_APPROVAL，故无法再修改，补链只能新建单据。
- 宣城单送审成功的机制：apply_trip_tool 创建时系统会推送确认卡片，用户在卡片中点击确认即完成送审；而会话之前创建的旧单据（如 0002）卡片可能已失效，只能走 Web/App 手动提交。
