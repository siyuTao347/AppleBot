package com.example.AppleBot.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.example.AppleBot.entity.pojo.TravelOrder;
import com.example.AppleBot.entity.pojo.UserAccount;
import com.example.AppleBot.entity.vo.TravelOrderRespVO;
import com.example.AppleBot.enums.TravelOrderStatus;
import com.example.AppleBot.enums.agentEnums.UserAgentStatus;
import com.example.AppleBot.mapper.TravelOrderMapper;
import com.example.AppleBot.service.TravelOrderService;
import com.example.AppleBot.service.UserAccountService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class TravelOrderServiceImpl extends ServiceImpl<TravelOrderMapper, TravelOrder> implements TravelOrderService {

    public static final String ORDER_NO_PREFIX = "TRV-";
    private static final int CITY_MAX_LENGTH = 64;
    private static final int REASON_MAX_LENGTH = 255;
    private static final Pattern ORDER_NO_PATTERN = Pattern.compile("TRV-\\d{8}-[A-Z0-9]{8}");

    @Resource
    private UserAccountService userAccountService;

    public static Optional<String> extractOrderNo(String text) {
        if (!StringUtils.hasText(text)) {
            return Optional.empty();
        }
        Matcher matcher = ORDER_NO_PATTERN.matcher(text);
        return matcher.find() ? Optional.of(matcher.group()) : Optional.empty();
    }

    @Override
    public List<TravelOrderRespVO> queryOrderByUserId(String userId) {
        return lambdaQuery().eq(TravelOrder::getUserId, userId)
                .orderByDesc(TravelOrder::getCreatedAt)
                .last("LIMIT 50")
                .list()
                .stream()
                .map(this::toRespVO)
                .toList();
    }

    @Override
    public Optional<TravelOrderRespVO> findByOrderNo(String userId, String orderNo) {
        if (!StringUtils.hasText(userId) || !StringUtils.hasText(orderNo)) {
            return Optional.empty();
        }
        Long uid = parseUserId(userId);
        return findOrderEntity(uid, orderNo.trim()).map(this::toRespVO);
    }

    @Override
    public TravelOrderRespVO createTravelOrder(String userId,
                                               String originCity,
                                               String destCity,
                                               LocalDate startDate,
                                               LocalDate endDate,
                                               String reason) {
        Long uid = parseUserId(userId);
        String origin = requireText(originCity, "出发城市", CITY_MAX_LENGTH);
        String dest = requireText(destCity, "到达城市", CITY_MAX_LENGTH);
        if (startDate == null) {
            throw new IllegalArgumentException("出发日期不能为空");
        }
        if (endDate != null && endDate.isBefore(startDate)) {
            throw new IllegalArgumentException("返程日期不能早于出发日期");
        }
        String normalizedReason = normalizeOptionalText(reason, "出差事由", REASON_MAX_LENGTH);

        // emp_no 为 NOT NULL，必须从可信的 user_account 表反查，不信任模型传参
        UserAccount account = userAccountService.getById(uid);
        if (account == null
                || account.getStatus() == null
                || account.getStatus() != UserAgentStatus.STATUS_ENABLED.getValue()) {
            throw new IllegalStateException("未找到有效的员工账号，无法提交差旅申请单");
        }

        TravelOrder order = TravelOrder.builder()
                .orderNo(generateOrderNo())
                .userId(account.getUserId())
                .empNo(account.getEmpNo())
                .originCity(origin)
                .destCity(dest)
                .startDate(startDate)
                .endDate(endDate)
                .reason(normalizedReason)
                .status(TravelOrderStatus.DRAFT.getCode())
                .build();

        if (!save(order)) {
            throw new IllegalStateException("差旅申请单保存失败，请稍后重试");
        }
        return toRespVO(order);
    }

    @Override
    public TravelOrderRespVO updateDraftOrder(String userId,
                                              String orderNo,
                                              String originCity,
                                              String destCity,
                                              LocalDate startDate,
                                              LocalDate endDate,
                                              String reason) {
        Long uid = parseUserId(userId);
        String normalizedOrderNo = requireText(orderNo, "差旅单号", CITY_MAX_LENGTH);
        TravelOrder existing = findOrderEntity(uid, normalizedOrderNo)
                .orElseThrow(() -> new IllegalStateException("未找到该差旅申请单"));
        if (!TravelOrderStatus.DRAFT.matches(existing.getStatus())) {
            throw new IllegalStateException("仅草稿状态的差旅申请单允许修改，当前状态："
                    + TravelOrderStatus.resolveLabel(existing.getStatus()));
        }

        String mergedOrigin = StringUtils.hasText(originCity)
                ? requireText(originCity, "出发城市", CITY_MAX_LENGTH) : existing.getOriginCity();
        String mergedDest = StringUtils.hasText(destCity)
                ? requireText(destCity, "到达城市", CITY_MAX_LENGTH) : existing.getDestCity();
        LocalDate mergedStart = startDate != null ? startDate : existing.getStartDate();
        LocalDate mergedEnd = endDate != null ? endDate : existing.getEndDate();
        if (mergedEnd != null && mergedEnd.isBefore(mergedStart)) {
            throw new IllegalArgumentException("返程日期不能早于出发日期");
        }
        String mergedReason = reason != null
                ? normalizeOptionalText(reason, "出差事由", REASON_MAX_LENGTH) : existing.getReason();

        boolean updated = lambdaUpdate()
                .set(TravelOrder::getOriginCity, mergedOrigin)
                .set(TravelOrder::getDestCity, mergedDest)
                .set(TravelOrder::getStartDate, mergedStart)
                .set(TravelOrder::getEndDate, mergedEnd)
                .set(TravelOrder::getReason, mergedReason)
                .eq(TravelOrder::getOrderNo, normalizedOrderNo)
                .eq(TravelOrder::getUserId, uid)
                .eq(TravelOrder::getStatus, TravelOrderStatus.DRAFT.getCode())
                .update();
        if (!updated) {
            throw new IllegalStateException("差旅申请单状态已变更，修改失败");
        }

        existing.setOriginCity(mergedOrigin);
        existing.setDestCity(mergedDest);
        existing.setStartDate(mergedStart);
        existing.setEndDate(mergedEnd);
        existing.setReason(mergedReason);
        return toRespVO(existing);
    }

    @Override
    public TravelOrderRespVO submitForApproval(String userId, String orderNo) {
        Long uid = parseUserId(userId);
        String normalizedOrderNo = requireText(orderNo, "差旅单号", CITY_MAX_LENGTH);

        boolean updated = lambdaUpdate()
                .set(TravelOrder::getStatus, TravelOrderStatus.PENDING_APPROVAL.getCode())
                .eq(TravelOrder::getOrderNo, normalizedOrderNo)
                .eq(TravelOrder::getUserId, uid)
                .eq(TravelOrder::getStatus, TravelOrderStatus.DRAFT.getCode())
                .update();

        TravelOrder current = findOrderEntity(uid, normalizedOrderNo)
                .orElseThrow(() -> new IllegalStateException("未找到该差旅申请单"));
        if (!updated) {
            if (TravelOrderStatus.PENDING_APPROVAL.matches(current.getStatus())) {
                throw new IllegalStateException("该差旅申请单已处于审批中，无需重复提交");
            }
            throw new IllegalStateException("当前状态为「"
                    + TravelOrderStatus.resolveLabel(current.getStatus()) + "」，无法提交审批");
        }
        return toRespVO(current);
    }

    private Optional<TravelOrder> findOrderEntity(Long userId, String orderNo) {
        return lambdaQuery()
                .eq(TravelOrder::getOrderNo, orderNo)
                .eq(TravelOrder::getUserId, userId)
                .oneOpt();
    }

    static Long parseUserId(String userId) {
        if (!StringUtils.hasText(userId)) {
            throw new IllegalArgumentException("无法识别当前用户身份");
        }
        try {
            long uid = Long.parseLong(userId.trim());
            if (uid <= 0) {
                throw new IllegalArgumentException("当前用户身份无效");
            }
            return uid;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("当前用户身份无效");
        }
    }

    static String requireText(String value, String fieldName, int maxLen) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalArgumentException(fieldName + "不能为空");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLen) {
            throw new IllegalArgumentException(fieldName + "长度不能超过 " + maxLen + " 个字符");
        }
        return trimmed;
    }

    private String normalizeOptionalText(String value, String fieldName, int maxLen) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLen) {
            throw new IllegalArgumentException(fieldName + "长度不能超过 " + maxLen + " 个字符");
        }
        return trimmed;
    }

    // shortcut: 8 位随机十六进制后缀避免引入发号器，高并发需严格递增序号时改为 Redis/DB 序列
    public static String generateBizNo(String prefix) {
        String datePart = LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
        return prefix + datePart + "-" + suffix;
    }

    private String generateOrderNo() {
        return generateBizNo(ORDER_NO_PREFIX);
    }

    private TravelOrderRespVO toRespVO(TravelOrder travelOrder) {
        return TravelOrderRespVO.builder()
                .userId(travelOrder.getUserId())
                .empNo(travelOrder.getEmpNo())
                .orderNo(travelOrder.getOrderNo())
                .originCity(travelOrder.getOriginCity())
                .destCity(travelOrder.getDestCity())
                .startDate(travelOrder.getStartDate())
                .endDate(travelOrder.getEndDate())
                .reason(travelOrder.getReason())
                .status(travelOrder.getStatus())
                .build();
    }
}
