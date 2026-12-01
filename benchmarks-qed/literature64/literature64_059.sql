CREATE TABLE COURSE (
    COURSE_ID int,
    TITLE int,
    DEPT_NAME int,
    CREDITS int
);

CREATE TABLE DEPARTMENT (
    DEPT_NAME int,
    BUILDING int,
    BUDGET int
);

CREATE TABLE INSTRUCTOR (
    ID int,
    NAME int,
    SALARY int,
    DEPT_NAME int
);

CREATE TABLE TEACHES (
    ID int,
    COURSE_ID int,
    SEC_ID int,
    YEAR int,
    SEMESTER int,
    INSTRUCTOR int
);

CREATE TABLE SECTION (
    COURSE_ID int,
    SEC_ID int,
    YEAR int,
    BUILDING int,
    ROOM_NUMBER int,
    TIME_SLOT_ID int
);

CREATE TABLE TAKES (
    ID int,
    COURSE_ID int,
    SEC_ID int,
    YEAR int,
    GRADE int
);

CREATE TABLE STUDENT (
    ID int,
    NAME int,
    DEPT_NAME int,
    TOT_CRED int
);

SELECT COURSE_ID, TITLE FROM COURSE;

SELECT COURSE_ID, TITLE FROM COURSE WHERE CREDITS > 3;
