# 配置文件说明

## 首次配置步骤

1. **复制配置模板**
   
   ```bash
   cp src/main/resources/application.yml.example src/main/resources/application.yml
   ```

2. **编辑配置文件**
   打开 `src/main/resources/application.yml`，填入你的实际配置信息：
   
   - 数据库用户名和密码
   - Redis 密码
   - 邮箱账号和密码
   - OpenAI API Key
   - 阿里云 OSS 密钥
   - JWT Secret（建议使用强随机字符串）

3. **验证配置**
   启动应用前，确保所有必填配置项都已正确填写。

## 环境变量方式（推荐）

为了更好的安全性，建议使用环境变量来管理敏感配置：

### 方式一：使用 Spring Profile

创建不同环境的配置文件：

- `application-dev.yml` - 开发环境
- `application-prod.yml` - 生产环境

在 `application.yml` 中设置：

```yaml
spring:
  profiles:
    active: dev  # 或 prod
```

### 方式二：使用环境变量

在 `application.yml` 中使用环境变量：

```yaml
spring:
  datasource:
    password: ${DB_PASSWORD:default-password}
  ai:
    openai:
      api-key: ${OPENAI_API_KEY}
```

然后在系统环境变量或启动脚本中设置：

```bash
export DB_PASSWORD=your-password
export OPENAI_API_KEY=your-api-key
```



```textile
https://bailian.console.aliyun.com/?tab=model#/model-market
以上是阿里云百炼大模型网址 建议使用qwen3-vl-plus

关于QQ邮箱的识别码获取 可以在QQ邮箱中点击设置-账号-POP3/IMAP/SMTP/Exchange/CardDAV/CalDAV服务 来获取自己QQ邮箱的识别码
```
