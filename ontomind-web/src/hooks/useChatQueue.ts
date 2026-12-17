import { useState, useRef, useCallback } from 'react';

export interface QueuedTask {
  id: string;
  content: string;
  status: 'queued';
  timestamp: string;
}

export interface UseChatQueueOptions {
  maxQueueSize?: number;
}

export interface SubmitResult {
  accepted: boolean;
  status: 'executing' | 'queued';
  taskId: string;
  reason?: string;
}

export interface UseChatQueueReturn {
  queue: QueuedTask[];
  isProcessing: boolean;
  currentTaskId: string | null;
  submit: (content: string) => SubmitResult;
  removeFromQueue: (taskId: string) => void;
  completeCurrent: () => string | null;
  cancelCurrent: () => string | null;
  getSignal: () => AbortSignal;
}

let _taskCounter = 0;
function generateTaskId(): string {
  _taskCounter++;
  return `q_${Date.now()}_${_taskCounter}`;
}

export function useChatQueue(opts?: UseChatQueueOptions): UseChatQueueReturn {
  const maxQueueSize = opts?.maxQueueSize ?? 10;
  const [queue, setQueue] = useState<QueuedTask[]>([]);
  const [isProcessing, setIsProcessing] = useState(false);
  const [currentTaskId, setCurrentTaskId] = useState<string | null>(null);

  const queueRef = useRef(queue);
  queueRef.current = queue;
  const isProcessingRef = useRef(isProcessing);
  isProcessingRef.current = isProcessing;
  const cancelledRef = useRef(false); // 防止 finally 中 completeCurrent 二次出队

  const abortControllerRef = useRef<AbortController>(new AbortController());

  const getSignal = useCallback((): AbortSignal => abortControllerRef.current.signal, []);

  const submit = useCallback((content: string): SubmitResult => {
    if (queueRef.current.length >= maxQueueSize) {
      return {
        accepted: false,
        status: 'queued',
        taskId: '',
        reason: '队列已满，请等待当前任务完成后重试',
      };
    }
    const taskId = generateTaskId();
    const task: QueuedTask = {
      id: taskId,
      content,
      status: 'queued',
      timestamp: new Date().toISOString(),
    };
    if (isProcessingRef.current) {
      setQueue(prev => [...prev, task]);
      return { accepted: true, status: 'queued', taskId };
    }
    setIsProcessing(true);
    setCurrentTaskId(taskId);
    abortControllerRef.current = new AbortController();
    return { accepted: true, status: 'executing', taskId };
  }, [maxQueueSize]);

  const removeFromQueue = useCallback((taskId: string) => {
    setQueue(prev => prev.filter(t => t.id !== taskId));
  }, []);

  const completeCurrent = useCallback((): string | null => {
    if (cancelledRef.current) {
      cancelledRef.current = false;
      return null;
    }
    const q = queueRef.current;
    if (q.length > 0) {
      const [next, ...rest] = q;
      setQueue(rest);
      setIsProcessing(true);
      setCurrentTaskId(next.id);
      abortControllerRef.current = new AbortController();
      return next.content;
    }
    setIsProcessing(false);
    setCurrentTaskId(null);
    return null;
  }, []);

  const cancelCurrent = useCallback((): string | null => {
    cancelledRef.current = true;
    abortControllerRef.current.abort();
    const q = queueRef.current;
    if (q.length > 0) {
      const [next, ...rest] = q;
      setQueue(rest);
      setIsProcessing(true);
      setCurrentTaskId(next.id);
      abortControllerRef.current = new AbortController();
      return next.content;
    }
    setIsProcessing(false);
    setCurrentTaskId(null);
    abortControllerRef.current = new AbortController();
    return null;
  }, []);

  return {
    queue,
    isProcessing,
    currentTaskId,
    submit,
    removeFromQueue,
    completeCurrent,
    cancelCurrent,
    getSignal,
  };
}
