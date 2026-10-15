package com.sharedagent.core;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Component;

/** Shared by admin probes and generation. At most 2 upstream requests, 1 per connection. */
@Component
public class ModelPermits {
    private final Set<String> busy=new HashSet<>();
    public synchronized Lease acquire(String profile){
        if(busy.size()>=2||!busy.add(profile))return null;
        return new Lease(profile);
    }
    public final class Lease implements AutoCloseable {
        private final String profile; private final AtomicBoolean closed=new AtomicBoolean();
        private Lease(String profile){this.profile=profile;}
        public void close(){if(closed.compareAndSet(false,true))synchronized(ModelPermits.this){busy.remove(profile);}}
    }
}
