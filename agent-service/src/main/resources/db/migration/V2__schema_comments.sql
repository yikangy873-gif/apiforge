-- 公共 Agent 专库中文数据字典。追加迁移，不修改已应用的 V1 脚本。

COMMENT ON TABLE agent_documents IS '公共 Agent 专库文档存储：按 bucket 保存模型连接、接入方、Agent 配置、任务、幂等与审计；不存业务数据库行。';
COMMENT ON COLUMN agent_documents.bucket IS '文档分类：profiles 模型连接、clients 接入方、settings Agent 配置、tasks 任务、idempotency 幂等记录、audit 审计。';
COMMENT ON COLUMN agent_documents.id IS '分类内文档标识，与 bucket 组成主键；不同分类的标识格式由应用层定义。';
COMMENT ON COLUMN agent_documents.payload IS '分类对应的完整 JSON 文档；数据库限制 payload::text 的 UTF-8 字节数不超过 524288。模型密钥加密保存，接入凭据保存摘要，主密钥在库外。';
COMMENT ON COLUMN agent_documents.updated_at IS '文档最近插入或更新的数据库时间（带时区），不等同于 payload 中的业务时间或过期时间。';
COMMENT ON INDEX agent_documents_scope IS '按文档分类与 payload.clientId 建立的表达式索引，辅助接入方作用域查询；授权仍由应用层校验。';
COMMENT ON INDEX agent_documents_expiry IS '按文档分类与 payload.expiresAt 文本建立的表达式索引；过期清理由应用执行，索引本身不会自动删除记录。';
