# TODO 补充参数校验
# TODO 增加日志
def load(path):
    return open(path, encoding="utf-8")

# TODO 处理文件不存在
def safe_load(path):
    return load(path)
