package tw.idempiere.rest;

import java.util.HashSet;
import java.util.Set;

import com.trekglobal.idempiere.rest.api.ResourceExtension;

public class CalloutResourceExtension implements ResourceExtension {

    @Override
    public Set<Class<?>> getResourceClasses() {
        Set<Class<?>> classes = new HashSet<>();
        classes.add(CalloutResourceImpl.class);
        return classes;
    }
}
