package com.example.AppleBot.tools;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.example.AppleBot.entity.pojo.TravelOrder;
import com.example.AppleBot.entity.pojo.UserAccount;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.TravelOrderStatus;
import com.example.AppleBot.enums.agentEnums.UserAgentStatus;
import com.example.AppleBot.mapper.TravelOrderMapper;
import com.example.AppleBot.service.UserAccountService;
import com.example.AppleBot.service.impl.TravelOrderServiceImpl;
import io.agentscope.core.agent.RuntimeContext;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TravelOrderToolsTest {

    @Mock
    private TravelOrderMapper travelOrderMapper;

    @Mock
    private UserAccountService userAccountService;

    private TravelOrderServiceImpl travelOrderService;
    private TravelOrderTools travelOrderTools;

    @BeforeAll
    static void initTableInfo() {
        if (TableInfoHelper.getTableInfo(TravelOrder.class) == null) {
            TableInfoHelper.initTableInfo(
                    new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                    TravelOrder.class);
        }
    }

    @BeforeEach
    void setUp() {
        travelOrderService = new TravelOrderServiceImpl();
        ReflectionTestUtils.setField(travelOrderService, "baseMapper", travelOrderMapper);
        ReflectionTestUtils.setField(travelOrderService, "entityClass", TravelOrder.class);
        ReflectionTestUtils.setField(travelOrderService, "mapperClass", TravelOrderMapper.class);
        ReflectionTestUtils.setField(travelOrderService, "userAccountService", userAccountService);

        travelOrderTools = new TravelOrderTools();
        ReflectionTestUtils.setField(travelOrderTools, "travelOrderService", travelOrderService);
    }

    @Test
    @DisplayName("正常参数提交差旅单：反查员工号写入 travel_order 并返回单号")
    void applyTripTool_validInput_insertsDraftOrder() {
        UserAccount user = UserAccount.builder()
                .userId(1L)
                .empNo("E0001")
                .status(UserAgentStatus.STATUS_ENABLED.getValue())
                .build();
        when(userAccountService.getById(1L)).thenReturn(user);
        when(travelOrderMapper.insert(any(TravelOrder.class))).thenReturn(1);

        RuntimeContext ctx = RuntimeContext.builder().userId("1").sessionId("s-1").build();
        String result = travelOrderTools.applyTripTool(ctx, " 北京 ", " 上海 ", "2026-12-05", "2026-12-07", "客户交流");

        ArgumentCaptor<TravelOrder> captor = ArgumentCaptor.forClass(TravelOrder.class);
        verify(travelOrderMapper).insert(captor.capture());
        TravelOrder saved = captor.getValue();

        assertEquals(1L, saved.getUserId());
        assertEquals("E0001", saved.getEmpNo());
        assertEquals("北京", saved.getOriginCity());
        assertEquals("上海", saved.getDestCity());
        assertEquals(LocalDate.of(2026, 12, 5), saved.getStartDate());
        assertEquals(LocalDate.of(2026, 12, 7), saved.getEndDate());
        assertEquals("客户交流", saved.getReason());
        assertEquals("DRAFT", saved.getStatus());
        assertTrue(saved.getOrderNo().startsWith("TRV-"));
        assertTrue(result.contains(saved.getOrderNo()));
        assertTrue(result.contains("北京 -> 上海"));
    }

    @Test
    @DisplayName("日期非法或返程早于出发日期时拦截，不落库")
    void applyTripTool_invalidDates_rejectsWithoutInsert() {
        RuntimeContext ctx = RuntimeContext.builder().userId("1").sessionId("s-1").build();

        String badStart = travelOrderTools.applyTripTool(ctx, "北京", "上海", "2026/12/05", null, null);
        assertTrue(badStart.contains("出发日期格式无效"));

        String badEnd = travelOrderTools.applyTripTool(ctx, "北京", "上海", "2026-12-05", "2026-12-01", null);
        assertTrue(badEnd.contains("返程日期不能早于出发日期"));

        verifyNoInteractions(travelOrderMapper, userAccountService);
    }

    @Test
    @DisplayName("未识别身份或员工账号不存在/已停用时拦截，不落库")
    void applyTripTool_missingOrDisabledUser_rejectsWithoutInsert() {
        String noCtx = travelOrderTools.applyTripTool(null, "北京", "上海", "2026-12-05", null, null);
        assertTrue(noCtx.contains("无法识别当前用户身份"));

        when(userAccountService.getById(99L)).thenReturn(null);
        RuntimeContext ctx = RuntimeContext.builder().userId("99").sessionId("s-1").build();
        String missingUser = travelOrderTools.applyTripTool(ctx, "北京", "上海", "2026-12-05", null, null);
        assertTrue(missingUser.contains("未找到有效的员工账号"));

        verifyNoInteractions(travelOrderMapper);
    }

    @Test
    @DisplayName("修改草稿差旅单：仅更新传入字段，保留未传字段，且非草稿态拒绝修改")
    void updateTripTool_updatesDraftAndRejectsNonDraft() {
        TravelOrder existing = TravelOrder.builder()
                .orderNo("TRV-20261128-ABCD1234")
                .userId(1L)
                .empNo("E0001")
                .originCity("北京")
                .destCity("上海")
                .startDate(LocalDate.of(2026, 12, 5))
                .endDate(LocalDate.of(2026, 12, 7))
                .reason("客户交流")
                .status(TravelOrderStatus.DRAFT.getCode())
                .build();
        when(travelOrderMapper.selectOne(any())).thenReturn(existing);
        when(travelOrderMapper.update(isNull(), any())).thenReturn(1);

        RuntimeContext ctx = RuntimeContext.builder().userId("1").sessionId("s-1").build();
        String updated = travelOrderTools.updateTripTool(
                ctx, "TRV-20261128-ABCD1234", null, "杭州", "2026-12-06", null, null);
        assertTrue(updated.contains("TRV-20261128-ABCD1234"));
        assertTrue(updated.contains("北京 -> 杭州"));
        assertTrue(updated.contains("2026-12-06"));

        existing.setStatus(TravelOrderStatus.PENDING_APPROVAL.getCode());
        String rejected = travelOrderTools.updateTripTool(
                ctx, "TRV-20261128-ABCD1234", "深圳", null, null, null, null);
        assertTrue(rejected.contains("仅草稿状态"));
    }

    @Test
    @DisplayName("确认提交审批：CAS 从 DRAFT 变为 PENDING_APPROVAL，重复提交抛明确提示")
    void submitForApproval_transitionsDraftToPendingApproval() {
        TravelOrder afterSubmit = TravelOrder.builder()
                .orderNo("TRV-20261128-ABCD1234")
                .userId(1L)
                .empNo("E0001")
                .originCity("北京")
                .destCity("上海")
                .startDate(LocalDate.of(2026, 12, 5))
                .status(TravelOrderStatus.PENDING_APPROVAL.getCode())
                .build();
        when(travelOrderMapper.update(isNull(), any())).thenReturn(1, 0);
        when(travelOrderMapper.selectOne(any())).thenReturn(afterSubmit);

        TravelOrderRespVO submitted = travelOrderService.submitForApproval("1", "TRV-20261128-ABCD1234");
        assertEquals(TravelOrderStatus.PENDING_APPROVAL.getCode(), submitted.getStatus());

        IllegalStateException dup = assertThrows(IllegalStateException.class,
                () -> travelOrderService.submitForApproval("1", "TRV-20261128-ABCD1234"));
        assertTrue(dup.getMessage().contains("已处于审批中"));
    }
}
