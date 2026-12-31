package com.xiaoman.proxy;

import java.util.Collections;
import java.util.Iterator;
import java.util.List;

import io.nekohasekai.libbox.NetworkInterface;
import io.nekohasekai.libbox.NetworkInterfaceIterator;
import io.nekohasekai.libbox.StringIterator;

/** libbox 迭代器接口的简单 List 实现。 */
final class Iterators {

    private Iterators() {
    }

    static StringIterator strings(List<String> values) {
        return new StringListIterator(values == null ? Collections.emptyList() : values);
    }

    static NetworkInterfaceIterator interfaces(List<NetworkInterface> values) {
        return new NetworkInterfaceListIterator(
                values == null ? Collections.emptyList() : values);
    }

    private static final class StringListIterator implements StringIterator {
        private final List<String> values;
        private final Iterator<String> iterator;

        StringListIterator(List<String> values) {
            this.values = values;
            this.iterator = values.iterator();
        }

        @Override
        public boolean hasNext() {
            return iterator.hasNext();
        }

        @Override
        public int len() {
            return values.size();
        }

        @Override
        public String next() {
            return iterator.next();
        }
    }

    private static final class NetworkInterfaceListIterator implements NetworkInterfaceIterator {
        private final Iterator<NetworkInterface> iterator;

        NetworkInterfaceListIterator(List<NetworkInterface> values) {
            this.iterator = values.iterator();
        }

        @Override
        public boolean hasNext() {
            return iterator.hasNext();
        }

        @Override
        public NetworkInterface next() {
            return iterator.next();
        }
    }
}
