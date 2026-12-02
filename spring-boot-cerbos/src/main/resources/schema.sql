-- The reports. classification and owner are the attributes that the Cerbos policy decides on; the
-- application sends them as AuthZEN resource properties and filters this table with query plans
CREATE TABLE reports (
    id             VARCHAR(64)  PRIMARY KEY,
    title          VARCHAR(200) NOT NULL,
    classification VARCHAR(16)  NOT NULL CHECK (classification IN ('public', 'internal', 'confidential')),
    owner          VARCHAR(64)  NOT NULL
);

CREATE SEQUENCE report_numbers START WITH 1;
