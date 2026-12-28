# 原始数据集获取说明（data-sources）

仓库中**不包含**原始大数据文件（体积超过 Git 托管平台单文件 100MB 限制），仅保留获取说明与可复现脚本。

## OULAD 开放大学学习分析数据集

- 数据集名称：Open University Learning Analytics Dataset (OULAD)
- 许可协议：CC BY 4.0（开放大学与 Jisc 联合发布）
- 官方下载地址（UCI Machine Learning Repository 镜像）：
  https://archive.ics.uci.edu/static/public/349/open+university+learning+analytics+dataset.zip
- 官方页面：https://archive.ics.uci.edu/dataset/349/open+university+learning+analytics+dataset

## 放置目录

下载 `open+university+learning+analytics+dataset.zip` 后：

1. 压缩包放在：`data-sources/oulad/oulad-uci.zip`
2. 解压后的 CSV 文件放在：`data-sources/oulad/extracted/`
   其中课设导入脚本 `源码/scripts/import-oulad.py` 默认读取：
   `data-sources/oulad/extracted/studentVle.csv`（约 453MB，共 10,655,280 行）

## 导入命令（在虚拟机或能连数据库的机器上执行）

```bash
cd 源码
# 全量导入 1065 万行到 learning_behavior_log（自增主键表）
python3 scripts/import-oulad.py --fresh --batch 4000

# 导入 100 万行到 learning_behavior_log_opt（AUTO_RANDOM 对照表）
python3 scripts/import-oulad.py --table learning_behavior_log_opt --limit 1000000 --fresh --batch 4000

# 生成合成业务数据与学习行为事件（含热点/单调/大Value）
python3 scripts/gen-bigdata.py --reset --reset-events --reset-mongo

# 数据行数、空间、倾斜特征验证
python3 scripts/verify-data.py
```
