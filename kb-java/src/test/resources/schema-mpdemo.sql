-- MyBatis-Plus × Boot 4 冒烟测试表（H2，内存库，进程退出即消失）
DROP TABLE IF EXISTS demo_user;
CREATE TABLE demo_user (
    id           BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    username     VARCHAR(64)  NOT NULL,
    display_name VARCHAR(128),
    created_at   TIMESTAMP
);
