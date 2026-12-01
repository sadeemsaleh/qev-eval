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

SELECT EMP.JOB, MIN(EMP.SAL) AS MIN_SAL, MIN(EMP.DEPTNO) AS MIN_DEPTNO, SUM(EMP.SAL) + 1 AS SUM_SAL_PLUS, MAX(EMP.SAL) AS MAX_SAL, SUM(EMP.SAL) AS SUM_SAL_2, COUNT(*) AS COUNT_SAL, COUNT(EMP.MGR) AS COUNT_MGR FROM EMP AS EMP INNER JOIN DEPT AS DEPT ON EMP.JOB = DEPT.NAME GROUP BY EMP.JOB, DEPT.NAME;

SELECT t1.JOB, t1.MIN_SAL, t1.MIN_DEPTNO, CAST(t1.SUM_SAL_2 * t2.$f1 AS INTEGER) + 1 AS SUM_SAL_PLUS, t1.MAX_SAL, CAST(t1.SUM_SAL_2 * t2.$f1 AS INTEGER) AS SUM_SAL_2, t1.COUNT_SAL * t2.$f1 AS COUNT_SAL, t1.COUNT_MGR * t2.$f1 AS COUNT_MGR FROM (SELECT EMP0.JOB, MIN(EMP0.SAL) AS MIN_SAL, MIN(EMP0.DEPTNO) AS MIN_DEPTNO, SUM(EMP0.SAL) AS SUM_SAL_2, MAX(EMP0.SAL) AS MAX_SAL, COUNT(*) AS COUNT_SAL, COUNT(EMP0.MGR) AS COUNT_MGR FROM EMP AS EMP0 GROUP BY EMP0.JOB) AS t1 INNER JOIN (SELECT DEPT0.NAME, COUNT(*) AS $f1 FROM DEPT AS DEPT0 GROUP BY DEPT0.NAME) AS t2 ON t1.JOB = t2.NAME;
