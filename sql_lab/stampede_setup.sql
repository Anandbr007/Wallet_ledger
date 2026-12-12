-- Two users, wallet A (id 4) funded with Rs 500 (50,000 paise), wallet B (id 5) empty.
INSERT INTO users (name, email, phone) VALUES ('Asha','asha@example.com','+919000000001'),('Rahul','rahul@example.com','+919000000002');
INSERT INTO accounts (kind, user_id, label) VALUES ('USER_WALLET', 2, 'main'), ('USER_WALLET', 3, 'main');
WITH t AS (INSERT INTO transfers (type,status,amount,from_account_id,to_account_id,initiated_by)
           VALUES ('TOPUP','COMPLETED',50000,1,4,2) RETURNING id),
     e AS (INSERT INTO ledger_entries (transfer_id,account_id,direction,amount)
           SELECT id,1,'D',50000 FROM t UNION ALL SELECT id,4,'C',50000 FROM t)
UPDATE accounts SET balance = CASE id WHEN 1 THEN -50000 WHEN 4 THEN 50000 ELSE balance END WHERE id IN (1,4);
