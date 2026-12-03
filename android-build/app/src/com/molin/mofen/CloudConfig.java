package com.molin.mofen;

/**
 * 云端备份仓库配置。
 * 私有记录仓库，与公开的更新仓库分开，避免顾客姓名和收款信息出现在公开仓库。
 * 构建时会把 OWNER 替换成实际 GitHub 用户名。
 */
final class CloudConfig {
    static final String RECORDS_REPO = "2405646728/mofen-records";

    private CloudConfig() {}
}
