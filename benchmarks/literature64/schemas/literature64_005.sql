CREATE TABLE DEPTS (
    DNAME int,
    DPROJ int
);

CREATE TABLE TEAMS (
    TMEMBER int references PAYROLL(EMPL),
    TPROJ int
);

CREATE TABLE PAYROLL (
    EMPL int,
    PDEPT int,
    PRIMARY KEY (EMPL)
);
