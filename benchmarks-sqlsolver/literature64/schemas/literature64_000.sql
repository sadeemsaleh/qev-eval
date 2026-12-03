CREATE TABLE ITP (
    ITEMN int,
    PONUM int
);

CREATE TABLE ITM (
    ITEMN int,
    TYPE int,
    PRIMARY KEY (ITEMN)
);

CREATE TABLE PUR (
    PONUM int,
    ODATE int,
    VENDN int
);
