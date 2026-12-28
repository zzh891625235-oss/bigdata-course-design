const fs = require('fs');
const db = db.getSiblingDB('zhitu_ai');
const endAt = Date.now() + 120000; // 最长运行 120s 兜底，正常由脚本到期 docker stop 结束
let seq = 0;
while (Date.now() < endAt) {
  const t0 = Date.now();
  let status = "OK", code = 0;
  try {
    db.fault_probe_mongo.insertOne(
      { seq: seq, clientTs: t0 },
      { writeConcern: { w: "majority", wtimeout: 1500 } }
    );
  } catch (e) {
    status = "FAIL";
    code = e.code || -1;
  }
  const t1 = Date.now();
  fs.appendFileSync("/logs/mongo_probe.csv", t0 + "," + status + "," + (t1 - t0) + "," + code + "\n");
  seq++;
  sleep(Math.max(50, 200 - (t1 - t0)));
}
