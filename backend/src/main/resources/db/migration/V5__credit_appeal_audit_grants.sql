-- V4 新增表的运行时授权（7.2.5、7.5.5）。
--
-- V3 已为 8 张核心表与三张结果表授权；本迁移只补 V4 引入的 appeal 与 audit。
-- 边界：两者都只给业务写账号；预测账号不接触申诉与审计（ADR-4）。
-- audit 只授予 INSERT/SELECT，靠数据库层保证不可改、不可删（7.5.5）。

GRANT SELECT, INSERT, UPDATE ON seatwise.appeal TO 'seatwise_app'@'%';
GRANT INSERT, SELECT ON seatwise.audit TO 'seatwise_app'@'%';
