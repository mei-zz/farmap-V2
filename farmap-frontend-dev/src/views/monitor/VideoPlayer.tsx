interface Props {
  videoUrl: string;
  title?: string;
  style?: React.CSSProperties;
}

export default function VideoPlayer(props: Props) {
  return (
    <>
      {props.videoUrl.length === 0 ? (
        <div>请从监控列表选择视频以预览。</div>
      ) : (
        <iframe
          src={props.videoUrl}
          title={props.title || "实时监控画面"}
          allow="autoplay; fullscreen; encrypted-media; picture-in-picture"
          allowFullScreen
          referrerPolicy="no-referrer"
          style={{
            border: "none",
            width: "100%",
            height: "100%",
            display: "block",
            background: "#0f1b16",
            ...props.style,
          }}></iframe>
      )}
    </>
  );
}
