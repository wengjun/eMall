package com.emall.inventory.repository;

import java.util.concurrent.Callable;
import org.apache.ibatis.cache.CacheKey;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;

@Intercepts({
        @Signature(type = Executor.class, method = "query",
                args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class}),
        @Signature(type = Executor.class, method = "query", args = {MappedStatement.class, Object.class,
                RowBounds.class, ResultHandler.class, CacheKey.class, BoundSql.class})})
final class InventoryReadCheckpoint implements Interceptor {
    final ThreadLocal<Callable<Void>> afterFirstItemRead = new ThreadLocal<>();

    @Override
    public Object intercept(Invocation call) throws Throwable {
        var result = call.proceed();
        var hook = afterFirstItemRead.get();
        var statement = (MappedStatement) call.getArgs()[0];
        if (hook != null && statement.getId().startsWith(InventoryItemMapper.class.getName() + ".")) {
            afterFirstItemRead.remove();
            hook.call();
        }
        return result;
    }
}
