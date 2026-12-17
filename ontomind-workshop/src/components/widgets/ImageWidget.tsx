import React, { useState } from 'react';
import { Image, Typography } from 'antd';
import type { WorkshopWidget, ImageConfig } from '@workshop/types';

const { Text } = Typography;

interface Props { widget: WorkshopWidget; }

const ImageWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as ImageConfig;
  const [previewOpen, setPreviewOpen] = useState(false);

  const imgUrl = config.url || 'https://placehold.co/600x400/1677ff/fff?text=Image';
  const fit = config.fit || 'cover';

  return (
    <div>
      <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>
      <div style={{ marginTop: 4 }}>
        <img
          src={imgUrl}
          alt={config.alt || widget.title}
          onClick={() => setPreviewOpen(true)}
          style={{
            width: config.width || '100%', height: config.height || 200,
            objectFit: fit, borderRadius: 4, cursor: 'pointer',
            display: 'block',
          }}
          onError={(e) => { (e.target as HTMLImageElement).src = 'https://placehold.co/400x200/eee/999?text=Load+Failed'; }}
        />
        <Image src={imgUrl} style={{ display: 'none' }}
          preview={{ visible: previewOpen, onVisibleChange: setPreviewOpen }} />
      </div>
    </div>
  );
};

export default ImageWidget;
