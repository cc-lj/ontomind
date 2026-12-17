import { useState, useCallback, useEffect, useRef } from 'react';

export interface PageResult<T> {
  content: T[];
  totalElements: number;
  totalPages: number;
  number: number;
  size: number;
}

export interface PaginationState {
  current: number;
  pageSize: number;
  total: number;
}

/**
 * 通用服务端分页 Hook
 *
 * @param fetchFn 分页请求函数，接收 page(0-based) 和 size
 * @param deps 依赖数组，变化时重新加载第一页
 *
 * 用法:
 * ```tsx
 * const { data, loading, pagination, handleTableChange } = usePagination(
 *   (page, size) => myApi.list({ page, size }),
 *   []
 * );
 * <Table dataSource={data} loading={loading}
 *   pagination={{ ...pagination, showSizeChanger: true }}
 *   onChange={handleTableChange} />
 * ```
 */
export function usePagination<T>(
  fetchFn: (page: number, size: number) => Promise<PageResult<T>>,
  deps: any[] = [],
) {
  const [data, setData] = useState<T[]>([]);
  const [loading, setLoading] = useState(false);
  const [pagination, setPagination] = useState<PaginationState>({
    current: 1,
    pageSize: 10,
    total: 0,
  });
  const pageSizeRef = useRef(pagination.pageSize);

  const fetch = useCallback(
    async (page: number, size: number) => {
      setLoading(true);
      try {
        const result = await fetchFn(page, size);
        setData(result.content);
        setPagination((prev) => ({
          ...prev,
          current: result.number + 1, // Spring Page is 0-based
          pageSize: result.size,
          total: result.totalElements,
        }));
      } finally {
        setLoading(false);
      }
    },
    // eslint-disable-next-line react-hooks/exhaustive-deps
    deps,
  );

  useEffect(() => {
    fetch(0, pageSizeRef.current);
  }, [fetch]);

  const handleTableChange = (pag: { current?: number; pageSize?: number }) => {
    const page = (pag.current ?? pagination.current) - 1;
    const size = pag.pageSize ?? pagination.pageSize;
    pageSizeRef.current = size;
    fetch(page, size);
  };

  return { data, loading, pagination, fetch, handleTableChange };
}
