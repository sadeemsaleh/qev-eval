CREATE TABLE `account`
(
    `acctno`  int         not null,
    `type`    varchar(20) not null,
    `balance` int         not null
);

CREATE TABLE `bonus`
(
    `ename` varchar(20) not null,
    `job`   varchar(10) not null,
    `sal`   int         not null,
    `comm`  int         not null
);

CREATE TABLE `dept`
(
    `deptno` int primary key not null,
    `name`   varchar(10)     not null
);

CREATE TABLE `emp`
(
    `empno`    int primary key not null,
    `ename`    varchar(20)     not null,
    `job`      varchar(10)     not null,
    `mgr`      int             null,
    `hiredate` int             not null,
    `sal`      int             not null,
    `comm`     int             not null,
    `deptno`   int not null,
    `slacker`  tinyint
);

CREATE TABLE `T`
(
    `K0`    varchar(20) not null,
    `C1`    varchar(20),
    `F1_A0` int         not null,
    `F2_A0` tinyint     not null,
    `F0_C0` int         not null,
    `F1_C0` int,
    `F0_C1` int         not null,
    `F1_C2` int         not null,
    `F2_C3` int         not null
);

CREATE TABLE ANON
(
    c INT
);

SELECT * FROM (SELECT DEPT.NAME, DEPT.DEPTNO FROM DEPT AS DEPT UNION ALL SELECT t4.NAME, t4.DEPTNO FROM (SELECT DEPT0.NAME, DEPT0.DEPTNO, COUNT(*) FROM DEPT AS DEPT0 GROUP BY DEPT0.NAME, DEPT0.DEPTNO UNION ALL SELECT DEPT1.NAME, DEPT1.DEPTNO, COUNT(*) FROM DEPT AS DEPT1 GROUP BY DEPT1.NAME, DEPT1.DEPTNO) AS t4) AS t6 UNION ALL SELECT DEPT2.NAME, DEPT2.DEPTNO FROM DEPT AS DEPT2;

SELECT DEPT3.NAME, DEPT3.DEPTNO FROM DEPT AS DEPT3 UNION ALL SELECT DEPT4.NAME, DEPT4.DEPTNO FROM DEPT AS DEPT4 GROUP BY DEPT4.NAME, DEPT4.DEPTNO UNION ALL SELECT DEPT5.NAME, DEPT5.DEPTNO FROM DEPT AS DEPT5 GROUP BY DEPT5.NAME, DEPT5.DEPTNO UNION ALL SELECT DEPT6.NAME, DEPT6.DEPTNO FROM DEPT AS DEPT6;
