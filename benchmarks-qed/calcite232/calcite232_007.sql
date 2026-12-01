CREATE TABLE account (
    acctno int not null,
    type varchar(20) not null,
    balance int not null
);

CREATE TABLE bonus (
    ename varchar(20) not null,
    job varchar(10) not null,
    sal int not null,
    comm int not null
);

CREATE TABLE dept (
    deptno int not null,
    name varchar(10) not null,
    PRIMARY KEY (deptno)
);

CREATE TABLE emp (
    empno int not null,
    ename varchar(20) not null,
    job varchar(10) not null,
    mgr int,
    hiredate int not null,
    sal int not null,
    comm int not null,
    deptno int not null,
    slacker tinyint,
    PRIMARY KEY (empno)
);

CREATE TABLE T (
    K0 varchar(20) not null,
    C1 varchar(20),
    F1_A0 int not null,
    F2_A0 tinyint not null,
    F0_C0 int not null,
    F1_C0 int,
    F0_C1 int not null,
    F1_C2 int not null,
    F2_C3 int not null
);

CREATE TABLE ANON (
    c INT
);

SELECT * FROM EMP AS EMP WHERE EMP.DEPTNO = 7 AND EMP.EMPNO = 10 AND EMP.MGR IS NULL AND EMP.EMPNO = 10;

SELECT 10 AS EMPNO, EMP0.ENAME, EMP0.JOB, NULL AS MGR, EMP0.HIREDATE, EMP0.SAL, EMP0.COMM, 7 AS DEPTNO, EMP0.SLACKER FROM EMP AS EMP0 WHERE EMP0.DEPTNO = 7 AND EMP0.MGR IS NULL AND EMP0.EMPNO = 10;
