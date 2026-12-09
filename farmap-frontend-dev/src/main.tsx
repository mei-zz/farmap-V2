import { StrictMode, useEffect, useState } from "react";
import { createRoot } from "react-dom/client";
import { RouterProvider } from "react-router/dom";
import { ConfigProvider, theme as antdTheme, type ThemeConfig } from "antd";
import "@/styles/tokens.css";
import router from "@/routes/routes.tsx";

const THEME_STORAGE_KEY = "farmap.theme.mode";

function resolveInitialTheme(): "light" | "dark" {
  if (typeof window === "undefined") return "light";
  try {
    const stored = window.localStorage.getItem(THEME_STORAGE_KEY);
    if (stored === "dark") return "dark";
    if (stored === "system" && typeof window.matchMedia === "function") {
      return window.matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light";
    }
  } catch {
    // ignore storage read errors
  }
  return "light";
}

// Apply stored theme immediately before first paint so non-workspace routes never flash light mode
const initialTheme = resolveInitialTheme();
if (typeof document !== "undefined") {
  document.documentElement.setAttribute("data-theme", initialTheme);
  document.documentElement.style.colorScheme = initialTheme;
}

const FONT_FAMILY =
  '"Noto Sans SC", -apple-system, BlinkMacSystemFont, "PingFang SC", "Microsoft YaHei", sans-serif';

const botanicalLightTheme: ThemeConfig = {
  token: {
    fontFamily: FONT_FAMILY,
    fontSize: 14,
    colorPrimary: "#152820",
    colorPrimaryHover: "#1F3B2F",
    colorPrimaryActive: "#102019",
    colorLink: "#3D7A52",
    colorLinkHover: "#235335",
    colorLinkActive: "#152820",
    colorSuccess: "#3D7A52",
    colorSuccessBg: "#E7F1EA",
    colorSuccessBorder: "#B8D8C2",
    colorWarning: "#D49B42",
    colorWarningBg: "#FDF5E8",
    colorWarningBorder: "#E7C896",
    colorError: "#C86D3B",
    colorErrorHover: "#A8562B",
    colorErrorBg: "#FDF4F0",
    colorErrorBorder: "#E8C5B5",
    colorInfo: "#3D7A52",
    colorInfoBg: "#EBF4EE",
    colorInfoBorder: "#B8D8C2",
    colorBgBase: "#F6F4EF",
    colorBgLayout: "#F6F4EF",
    colorBgContainer: "#FCFBF8",
    colorBgElevated: "#FCFBF8",
    colorTextBase: "#1E2A24",
    colorText: "#1E2A24",
    colorTextSecondary: "#4A554E",
    colorTextTertiary: "#7D7A72",
    colorTextQuaternary: "#8A867C",
    colorTextHeading: "#1E2A24",
    colorBorder: "#E6E2D8",
    colorBorderSecondary: "#EFECE4",
    controlOutline: "rgba(61, 122, 82, 0.16)",
    controlOutlineWidth: 2,
    borderRadius: 10,
    borderRadiusLG: 14,
    borderRadiusSM: 8,
    boxShadow: "0 8px 24px rgba(21, 40, 32, 0.06)",
    boxShadowSecondary: "0 12px 32px rgba(21, 40, 32, 0.10)",
  },
  components: {
    Button: {
      primaryShadow: "none",
      dangerShadow: "none",
      defaultShadow: "none",
      defaultBg: "#FCFBF8",
      defaultBorderColor: "#DFDBD2",
      defaultColor: "#1E2A24",
      defaultHoverBg: "#F2EFE8",
      defaultHoverBorderColor: "#B8B2A6",
      defaultHoverColor: "#1E2A24",
      defaultActiveBg: "#E9E5DC",
      defaultActiveBorderColor: "#B8B2A6",
      colorPrimary: "#152820",
      colorPrimaryHover: "#1F3B2F",
      colorPrimaryActive: "#102019",
      primaryColor: "#FCFBF8",
      dangerColor: "#B55427",
      borderRadius: 10,
    },
    Card: {
      colorBgContainer: "#FCFBF8",
      colorBorderSecondary: "#E6E2D8",
      borderRadiusLG: 14,
    },
    Input: {
      colorBgContainer: "#FFFFFF",
      activeBorderColor: "#3D7A52",
      hoverBorderColor: "#C5BFB2",
      activeShadow: "0 0 0 3px rgba(61, 122, 82, 0.10)",
      borderRadius: 10,
    },
    Select: {
      colorBgContainer: "#FFFFFF",
      optionSelectedBg: "#E7F1EA",
      optionSelectedColor: "#235335",
      optionActiveBg: "#F8F6F1",
      activeBorderColor: "#3D7A52",
      hoverBorderColor: "#C5BFB2",
      activeOutlineColor: "rgba(61, 122, 82, 0.12)",
      borderRadius: 10,
    },
    Tabs: {
      inkBarColor: "#152820",
      itemColor: "#7D7A72",
      itemHoverColor: "#1E2A24",
      itemSelectedColor: "#152820",
      itemActiveColor: "#152820",
    },
    Tag: {
      defaultBg: "#F2EFE8",
      defaultColor: "#4A554E",
    },
    Modal: {
      contentBg: "#FCFBF8",
      headerBg: "#FCFBF8",
      borderRadiusLG: 16,
    },
    Drawer: {
      colorBgElevated: "#FCFBF8",
    },
    Table: {
      headerBg: "#F6F4EF",
      headerColor: "#4A554E",
      rowHoverBg: "#F8F6F1",
      borderColor: "#E6E2D8",
    },
  },
};

const botanicalDarkTheme: ThemeConfig = {
  algorithm: antdTheme.darkAlgorithm,
  token: {
    fontFamily: FONT_FAMILY,
    fontSize: 14,
    colorPrimary: "#275841",
    colorPrimaryHover: "#316C50",
    colorPrimaryActive: "#1E4633",
    colorLink: "#5FB882",
    colorLinkHover: "#80CFA0",
    colorLinkActive: "#5FB882",
    colorSuccess: "#5FB882",
    colorSuccessBg: "rgba(95, 184, 130, 0.14)",
    colorSuccessBorder: "rgba(95, 184, 130, 0.34)",
    colorWarning: "#E0AE5C",
    colorWarningBg: "rgba(224, 174, 92, 0.15)",
    colorWarningBorder: "rgba(224, 174, 92, 0.36)",
    colorError: "#D98252",
    colorErrorHover: "#E59365",
    colorErrorBg: "rgba(217, 130, 82, 0.15)",
    colorErrorBorder: "rgba(217, 130, 82, 0.38)",
    colorInfo: "#5FB882",
    colorInfoBg: "rgba(95, 184, 130, 0.14)",
    colorInfoBorder: "rgba(95, 184, 130, 0.34)",
    colorBgBase: "#0E1613",
    colorBgLayout: "#0E1613",
    colorBgContainer: "#14201B",
    colorBgElevated: "#182721",
    colorTextBase: "#E8F0EB",
    colorText: "#E8F0EB",
    colorTextSecondary: "#B0C2B7",
    colorTextTertiary: "#889B90",
    colorTextQuaternary: "#65786D",
    colorTextHeading: "#E8F0EB",
    colorBorder: "#253830",
    colorBorderSecondary: "#1E2F28",
    controlOutline: "rgba(95, 184, 130, 0.22)",
    controlOutlineWidth: 2,
    borderRadius: 10,
    borderRadiusLG: 14,
    borderRadiusSM: 8,
  },
  components: {
    Button: {
      primaryShadow: "none",
      dangerShadow: "none",
      defaultShadow: "none",
      defaultBg: "#182721",
      defaultBorderColor: "#2F463C",
      defaultColor: "#E8F0EB",
      defaultHoverBg: "#1F332B",
      defaultHoverBorderColor: "#426455",
      defaultHoverColor: "#F4F7F5",
      colorPrimary: "#275841",
      colorPrimaryHover: "#316C50",
      colorPrimaryActive: "#1E4633",
      primaryColor: "#F4F7F5",
      dangerColor: "#F2B491",
      borderRadius: 10,
    },
    Card: {
      colorBgContainer: "#14201B",
      colorBorderSecondary: "#253830",
      borderRadiusLG: 14,
    },
    Input: {
      colorBgContainer: "#101A16",
      activeBorderColor: "#5FB882",
      hoverBorderColor: "#426455",
      activeShadow: "0 0 0 3px rgba(95, 184, 130, 0.18)",
      borderRadius: 10,
    },
    Select: {
      colorBgContainer: "#101A16",
      optionSelectedBg: "rgba(95, 184, 130, 0.18)",
      optionSelectedColor: "#9BE2B6",
      optionActiveBg: "#1B2C25",
      activeBorderColor: "#5FB882",
      hoverBorderColor: "#426455",
      borderRadius: 10,
    },
    Tabs: {
      inkBarColor: "#5FB882",
      itemColor: "#889B90",
      itemHoverColor: "#E8F0EB",
      itemSelectedColor: "#E8F0EB",
      itemActiveColor: "#E8F0EB",
    },
    Tag: {
      defaultBg: "#192922",
      defaultColor: "#B0C2B7",
    },
    Modal: {
      contentBg: "#14201B",
      headerBg: "#14201B",
      borderRadiusLG: 16,
    },
    Drawer: {
      colorBgElevated: "#14201B",
    },
    Table: {
      headerBg: "#16241E",
      headerColor: "#B0C2B7",
      rowHoverBg: "#1B2C25",
      borderColor: "#253830",
    },
  },
};

export function ThemeAwareApp() {
  const [resolved, setResolved] = useState<"light" | "dark">(() =>
    document.documentElement.getAttribute("data-theme") === "dark" ? "dark" : "light",
  );

  useEffect(() => {
    const sync = () => {
      setResolved(document.documentElement.getAttribute("data-theme") === "dark" ? "dark" : "light");
    };
    const observer = new MutationObserver(sync);
    observer.observe(document.documentElement, { attributes: true, attributeFilter: ["data-theme"] });
    return () => observer.disconnect();
  }, []);

  return (
    <ConfigProvider theme={resolved === "dark" ? botanicalDarkTheme : botanicalLightTheme}>
      <RouterProvider router={router} />
    </ConfigProvider>
  );
}

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <ThemeAwareApp />
  </StrictMode>,
);
