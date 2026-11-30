-- 共享工作区产生的业务记录统一关联这个系统身份，避免占用普通用户编号。
INSERT INTO sys_user (id, username, password_hash, real_name, status)
VALUES (-1, 'shared-workspace', '!', '共享工作区', 0);
