package com.example.AppleBot.tools.middleware.travelHook;

import com.example.AppleBot.entity.pojo.UserAccount;
import com.example.AppleBot.enums.UserAgentStatus;
import com.example.AppleBot.service.UserAccountService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.Optional;

@Service
public class TravelAccessService {
    private static final String TRAVEL_ACCESS_NOT_ENABLED_MESSAGE =
            "你尚未开通差旅服务权限，暂时无法通过 AppleBot 办理差旅业务。"
                    + "请联系管理员开通后再试。";
    private static final String INVALID_IDENTITY_MESSAGE =
            "暂时无法确认你的身份，请重新发起会话后再试。";
    private static final String TRAVEL_ACCOUNT_UNAVAILABLE_MESSAGE =
            "未找到有效的差旅服务账号，请联系管理员核实。";

    @Resource
    private UserAccountService userAccountService;

    public Optional<String> findAccessDeniedReason(String userId){
        if (!StringUtils.hasText(userId)) {
            return Optional.of(INVALID_IDENTITY_MESSAGE);
        }
        long accountId;
        try {
            accountId = Long.parseLong(userId.trim());
        } catch (NumberFormatException exception) {
            return Optional.of(INVALID_IDENTITY_MESSAGE);
        }

        if (accountId <= 0) {
            return Optional.of(INVALID_IDENTITY_MESSAGE);
        }
        UserAccount userAccount = userAccountService.getById(accountId);
        if(userAccount == null)
            return Optional.of(TRAVEL_ACCOUNT_UNAVAILABLE_MESSAGE);

        Integer status = userAccount.getStatus();

        if (status == null) {
            return Optional.of(TRAVEL_ACCOUNT_UNAVAILABLE_MESSAGE);
        }

        if (status == UserAgentStatus.STATUS_DISABLED.getValue()) {
            return Optional.of(TRAVEL_ACCESS_NOT_ENABLED_MESSAGE);
        }

        if (status != UserAgentStatus.STATUS_ENABLED.getValue()) {
            return Optional.of(TRAVEL_ACCOUNT_UNAVAILABLE_MESSAGE);
        }

        return Optional.empty();
    }
}
